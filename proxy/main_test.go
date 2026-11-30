package main

import (
	"bufio"
	"bytes"
	"compress/gzip"
	"crypto/tls"
	"crypto/x509"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"
)

func TestCAReuseAndOrphanProtection(t *testing.T) {
	directory := t.TempDir()
	_, fingerprint, err := loadCA(directory)
	if err != nil {
		t.Fatal(err)
	}
	original, _ := os.ReadFile(filepath.Join(directory, "mitmproxy-ca.pem"))
	_, again, err := loadCA(directory)
	if err != nil || again != fingerprint {
		t.Fatalf("CA changed: %s %v", again, err)
	}
	after, _ := os.ReadFile(filepath.Join(directory, "mitmproxy-ca.pem"))
	if !bytes.Equal(original, after) {
		t.Fatal("private key changed")
	}
	if err = os.Remove(filepath.Join(directory, "mitmproxy-ca.pem")); err != nil {
		t.Fatal(err)
	}
	if _, _, err = loadCA(directory); err == nil {
		t.Fatal("orphaned public CA was silently replaced")
	}
}

func TestCAMismatchPreservesFiles(t *testing.T) {
	directory := t.TempDir()
	if _, _, err := loadCA(directory); err != nil {
		t.Fatal(err)
	}
	path := filepath.Join(directory, "mitmproxy-ca-cert.cer")
	if err := os.WriteFile(path, []byte("preserve invalid public certificate"), 0600); err != nil {
		t.Fatal(err)
	}
	if _, _, err := loadCA(directory); err == nil {
		t.Fatal("mismatched public CA accepted")
	}
	data, _ := os.ReadFile(path)
	if string(data) != "preserve invalid public certificate" {
		t.Fatal("mismatched file overwritten")
	}
}

type events struct {
	sync.Mutex
	data []event
}

func (e *events) emit(value event) { e.Lock(); defer e.Unlock(); e.data = append(e.data, value) }
func (e *events) contains(kind, body string) bool {
	e.Lock()
	defer e.Unlock()
	for _, value := range e.data {
		if value["kind"] == kind && value["body"] == body && value["complete"] == true {
			return true
		}
	}
	return false
}

func proxyClient(t *testing.T, upstream *httptest.Server, trustOrigin bool, output *events) (*http.Client, *httptest.Server) {
	t.Helper()
	ca, _, err := loadCA(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	transport := http.DefaultTransport.(*http.Transport).Clone()
	transport.Proxy = nil
	transport.ForceAttemptHTTP2 = true
	transport.TLSClientConfig = &tls.Config{MinVersion: tls.VersionTLS12}
	if trustOrigin && upstream.TLS != nil {
		pool := x509.NewCertPool()
		pool.AddCert(upstream.Certificate())
		transport.TLSClientConfig.RootCAs = pool
	}
	t.Cleanup(transport.CloseIdleConnections)
	server := httptest.NewServer(newProxy(ca, transport, output.emit))
	t.Cleanup(server.Close)
	endpoint, _ := url.Parse(server.URL)
	roots := x509.NewCertPool()
	roots.AddCert(ca.Leaf)
	clientTransport := &http.Transport{Proxy: http.ProxyURL(endpoint), TLSClientConfig: &tls.Config{RootCAs: roots}, ForceAttemptHTTP2: true}
	t.Cleanup(clientTransport.CloseIdleConnections)
	return &http.Client{Transport: clientTransport, Timeout: 5 * time.Second}, server
}

func TestHTTPAndHTTPSHTTP2Capture(t *testing.T) {
	for _, secure := range []bool{false, true} {
		t.Run(map[bool]string{false: "HTTP", true: "HTTPS_HTTP2"}[secure], func(t *testing.T) {
			origin := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				data, _ := io.ReadAll(r.Body)
				w.Header().Add("X-Repeated", "one")
				w.Header().Add("X-Repeated", "two")
				w.Write(data)
			}))
			if secure {
				origin.EnableHTTP2 = true
				origin.StartTLS()
			} else {
				origin.Start()
			}
			defer origin.Close()
			output := &events{}
			client, _ := proxyClient(t, origin, true, output)
			response, err := client.Post(origin.URL+"/capture?q=1", "text/plain", strings.NewReader("observed payload"))
			if err != nil {
				t.Fatal(err)
			}
			data, err := io.ReadAll(response.Body)
			response.Body.Close()
			if err != nil || string(data) != "observed payload" {
				t.Fatalf("body: %q %v", data, err)
			}
			if secure && response.ProtoMajor != 2 {
				t.Fatalf("HTTP/2 was downgraded: %s", response.Proto)
			}
			if len(response.Header.Values("X-Repeated")) != 2 {
				t.Fatal("duplicate headers lost")
			}
			deadline := time.Now().Add(time.Second)
			for !output.contains("response", "observed payload") && time.Now().Before(deadline) {
				time.Sleep(time.Millisecond)
			}
			if !output.contains("request_update", "observed payload") || !output.contains("response", "observed payload") {
				t.Fatal("complete captured bodies missing")
			}
		})
	}
}

func TestUpstreamTLSIsVerified(t *testing.T) {
	origin := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { io.WriteString(w, "must not be accepted") }))
	defer origin.Close()
	client, _ := proxyClient(t, origin, false, &events{})
	response, err := client.Get(origin.URL)
	if err == nil {
		defer response.Body.Close()
		data, _ := io.ReadAll(response.Body)
		if string(data) == "must not be accepted" {
			t.Fatal("untrusted upstream TLS accepted")
		}
	}
}

func TestStreamingResponseIsNotBuffered(t *testing.T) {
	release := make(chan struct{})
	origin := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/event-stream")
		io.WriteString(w, "data: first\n\n")
		w.(http.Flusher).Flush()
		<-release
	}))
	defer func() { close(release); origin.Close() }()
	output := &events{}
	client, _ := proxyClient(t, origin, true, output)
	response, err := client.Get(origin.URL)
	if err != nil {
		t.Fatal(err)
	}
	line, err := bufio.NewReader(response.Body).ReadString('\n')
	response.Body.Close()
	if err != nil || line != "data: first\n" {
		t.Fatalf("stream delayed/lost: %q %v", line, err)
	}
}

func TestUpgradeRemainsBidirectional(t *testing.T) {
	origin := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		c, _, err := w.(http.Hijacker).Hijack()
		if err != nil {
			return
		}
		defer c.Close()
		io.WriteString(c, "HTTP/1.1 101 Switching Protocols\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n\r\n")
		io.Copy(c, c)
	}))
	defer origin.Close()
	_, proxy := proxyClient(t, origin, true, &events{})
	connection, err := net.DialTimeout("tcp", strings.TrimPrefix(proxy.URL, "http://"), time.Second)
	if err != nil {
		t.Fatal(err)
	}
	defer connection.Close()
	connection.SetDeadline(time.Now().Add(3 * time.Second))
	io.WriteString(connection, "GET "+origin.URL+"/socket HTTP/1.1\r\nHost: "+strings.TrimPrefix(origin.URL, "http://")+"\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n\r\n")
	reader := bufio.NewReader(connection)
	response, err := http.ReadResponse(reader, nil)
	if err != nil {
		t.Fatal(err)
	}
	if response.StatusCode != 101 {
		t.Fatalf("upgrade failed: %d", response.StatusCode)
	}
	connection.Write([]byte("echo"))
	data := make([]byte, 4)
	if _, err = io.ReadFull(reader, data); err != nil || string(data) != "echo" {
		t.Fatalf("upgrade relay: %q %v", data, err)
	}
}

func TestBodyCaptureIsBounded(t *testing.T) {
	var saved []byte
	complete := true
	original := bytes.Repeat([]byte{0xff}, bodyLimit*3)
	body := &observedBody{ReadCloser: io.NopCloser(bytes.NewReader(original)), notify: func(data []byte, done bool) { saved = append([]byte(nil), data...); complete = done }}
	data, err := io.ReadAll(body)
	body.Close()
	if err != nil || !bytes.Equal(data, original) {
		t.Fatal("forwarded payload changed")
	}
	if len(saved) != bodyLimit || complete {
		t.Fatalf("unbounded or falsely complete capture: %d %v", len(saved), complete)
	}
	encoded := event{}
	bodyFields(encoded, saved, false)
	if encoded["encoding"] != "base64" {
		t.Fatal("binary capture not encoded")
	}
}

func TestCompressedCaptureDecodesWithoutUnboundedExpansion(t *testing.T) {
	var compressed bytes.Buffer
	writer := gzip.NewWriter(&compressed)
	writer.Write(bytes.Repeat([]byte("x"), bodyLimit*3))
	writer.Close()
	e := event{}
	responseBodyFields(e, compressed.Bytes(), true, "gzip")
	if len(e["body"].(string)) != bodyLimit || e["complete"] != false {
		t.Fatal("decompressed capture exceeded the bound or was marked complete")
	}
	compressed.Reset()
	writer = gzip.NewWriter(&compressed)
	writer.Write([]byte("decoded response"))
	writer.Close()
	responseBodyFields(e, compressed.Bytes(), true, "gzip")
	if e["body"] != "decoded response" || e["complete"] != true {
		t.Fatal("gzip capture was not decoded")
	}
}

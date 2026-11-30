// The explicit HTTP(S) proxy uses ordinary sockets. No packet capture driver or WinDivert.
package main

import (
	"bufio"
	"bytes"
	"compress/gzip"
	"compress/zlib"
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"flag"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"time"
	"unicode/utf8"

	"github.com/elazarl/goproxy"
)

const engineVersion = "1.9.2"
const bodyLimit = 256 * 1024

type event map[string]any
type header struct {
	Name  string `json:"name"`
	Value string `json:"value"`
}
type flow struct {
	id      string
	started time.Time
}

func headers(h http.Header) []header {
	result := make([]header, 0, len(h))
	for name, values := range h {
		for _, value := range values {
			result = append(result, header{name, value})
		}
	}
	return result
}

// Observe without draining/buffering the network stream. Bound retained data and update rate.
type observedBody struct {
	io.ReadCloser
	mu       sync.Mutex
	saved    []byte
	total    int64
	last     time.Time
	finished bool
	notify   func([]byte, bool)
}

func (b *observedBody) Read(p []byte) (int, error) {
	n, err := b.ReadCloser.Read(p)
	b.mu.Lock()
	defer b.mu.Unlock()
	if b.finished {
		return n, err
	}
	b.total += int64(n)
	if len(b.saved) < bodyLimit {
		size := min(n, bodyLimit-len(b.saved))
		b.saved = append(b.saved, p[:size]...)
	}
	if err != nil {
		b.finish(err == io.EOF)
	} else if n > 0 && len(b.saved) < bodyLimit && time.Since(b.last) >= 250*time.Millisecond {
		b.last = time.Now()
		b.notify(b.saved, false)
	}
	return n, err
}
func (b *observedBody) finish(complete bool) {
	if !b.finished {
		b.finished = true
		b.notify(b.saved, complete && b.total <= bodyLimit)
	}
}
func (b *observedBody) Close() error {
	err := b.ReadCloser.Close()
	b.mu.Lock()
	defer b.mu.Unlock()
	b.finish(false)
	return err
}

func bodyFields(e event, data []byte, complete bool) {
	if utf8.Valid(data) && !strings.ContainsRune(string(data), 0) {
		e["body"] = string(data)
		e["encoding"] = "text"
	} else {
		e["body"] = base64.StdEncoding.EncodeToString(data)
		e["encoding"] = "base64"
	}
	e["complete"] = complete
}

func responseBodyFields(e event, data []byte, complete bool, encoding string) {
	// Decode the captured copy only; leave bytes and encoding headers on the network unchanged.
	var decoded io.ReadCloser
	var err error
	switch strings.ToLower(encoding) {
	case "gzip":
		decoded, err = gzip.NewReader(bytes.NewReader(data))
	case "deflate":
		decoded, err = zlib.NewReader(bytes.NewReader(data))
	default:
		bodyFields(e, data, complete)
		return
	}
	if err == nil {
		defer decoded.Close()
		content, readErr := io.ReadAll(io.LimitReader(decoded, bodyLimit+1))
		if readErr == nil || len(content) > 0 {
			bodyFields(e, content[:min(len(content), bodyLimit)], complete && readErr == nil && len(content) <= bodyLimit)
			return
		}
	}
	bodyFields(e, data, complete)
}

func newProxy(ca tls.Certificate, transport *http.Transport, emit func(event)) *goproxy.ProxyHttpServer {
	proxy := goproxy.NewProxyHttpServer()
	proxy.AllowHTTP2 = true
	proxy.Tr = transport
	proxy.ConnectDial = nil
	// Do not inherit GoProxy's default InsecureSkipVerify upstream transport.
	proxy.Logger = log.New(io.Discard, "", 0)
	proxy.OnRequest().HandleConnect(goproxy.FuncHttpsHandler(func(host string, ctx *goproxy.ProxyCtx) (*goproxy.ConnectAction, string) {
		return &goproxy.ConnectAction{Action: goproxy.ConnectMitm, TLSConfig: goproxy.TLSConfigFromCA(&ca)}, host
	}))
	var counter atomic.Uint64
	proxy.OnRequest().DoFunc(func(request *http.Request, ctx *goproxy.ProxyCtx) (*http.Request, *http.Response) {
		state := &flow{id: fmt.Sprintf("go-%d-%d", time.Now().UnixNano(), counter.Add(1)), started: time.Now()}
		ctx.UserData = state
		e := event{"kind": "request", "id": state.id, "method": request.Method, "url": request.URL.String(), "httpVersion": request.Proto, "headers": headers(request.Header), "startedAt": state.started.UTC().Format(time.RFC3339Nano), "hasBody": request.Body != nil && request.Body != http.NoBody, "source": "HTTP(S) proxy · GoProxy", "packageName": "", "uid": "", "appId": ""}
		if request.Host != "" {
			e["headers"] = append(e["headers"].([]header), header{"Host", request.Host})
		}
		bodyFields(e, nil, request.Body == nil || request.Body == http.NoBody)
		emit(e)
		if request.Body != nil && request.Body != http.NoBody {
			request.Body = &observedBody{ReadCloser: request.Body, notify: func(data []byte, complete bool) {
				update := event{"kind": "request_update", "id": state.id}
				bodyFields(update, data, complete)
				emit(update)
			}}
		}
		return request, nil
	})
	proxy.OnResponse().DoFunc(func(response *http.Response, ctx *goproxy.ProxyCtx) *http.Response {
		state, ok := ctx.UserData.(*flow)
		if !ok {
			return response
		}
		if response == nil {
			message := "Upstream connection failed"
			if ctx.Error != nil {
				message = ctx.Error.Error()
			}
			emit(event{"kind": "error", "id": state.id, "message": message, "durationMs": time.Since(state.started).Seconds() * 1000})
			return response
		}
		status, version, fields := response.StatusCode, response.Proto, headers(response.Header)
		encoding := response.Header.Get("Content-Encoding")
		notify := func(data []byte, complete bool) {
			e := event{"kind": "response", "id": state.id, "status": status, "statusText": http.StatusText(status), "httpVersion": version, "headers": fields, "durationMs": time.Since(state.started).Seconds() * 1000}
			responseBodyFields(e, data, complete, encoding)
			emit(e)
		}
		// A WebSocket upgrade must retain io.ReadWriteCloser for GoProxy's bidirectional relay.
		if status == http.StatusSwitchingProtocols {
			notify(nil, false)
			return response
		}
		empty := response.Body == nil || response.Body == http.NoBody
		notify(nil, empty)
		if !empty {
			response.Body = &observedBody{ReadCloser: response.Body, notify: notify}
		}
		return response
	})
	return proxy
}

func run() error {
	version := flag.Bool("version", false, "Print bundled engine version")
	prepare := flag.Bool("prepare", false, "Prepare CA without listening")
	keys := flag.String("keys", "", "WireGuard keys file for offline profile preparation")
	config := flag.String("config", "", "WireGuard profile output")
	metadata := flag.String("metadata", "", "WireGuard metadata output")
	endpoint := flag.String("endpoint", "", "VPN host:port")
	pkg := flag.String("package", "", "Android package included in the VPN")
	directory := flag.String("confdir", "", "Private certificate directory")
	port := flag.Int("port", 0, "Loopback TCP port")
	upstream := flag.String("upstream-ca", "", "Additional trusted upstream CA PEM")
	flag.Parse()
	if *version {
		fmt.Println("GoProxy " + engineVersion)
		return nil
	}
	if *directory == "" {
		return fmt.Errorf("--confdir is required")
	}
	ca, fingerprint, err := loadCA(*directory)
	if err != nil {
		return err
	}
	if *prepare {
		result := event{"certificateFingerprint": strings.ToUpper(fingerprint)}
		if *keys != "" || *config != "" || *metadata != "" || *endpoint != "" || *pkg != "" {
			profileHash, e := prepareVPN(*keys, *config, *metadata, *endpoint, *pkg)
			if e != nil {
				return e
			}
			result["profileFingerprint"] = profileHash
		}
		return json.NewEncoder(os.Stdout).Encode(result)
	}
	if *port < 1 || *port > 65535 {
		return fmt.Errorf("invalid loopback TCP port")
	}
	transport := http.DefaultTransport.(*http.Transport).Clone()
	transport.Proxy = nil
	transport.ForceAttemptHTTP2 = true
	transport.TLSClientConfig = &tls.Config{MinVersion: tls.VersionTLS12}
	if *upstream != "" {
		data, e := os.ReadFile(*upstream)
		if e != nil {
			return e
		}
		pool, e := x509.SystemCertPool()
		if e != nil {
			pool = x509.NewCertPool()
		}
		if !pool.AppendCertsFromPEM(data) {
			return fmt.Errorf("invalid upstream CA")
		}
		transport.TLSClientConfig.RootCAs = pool
	}
	defer transport.CloseIdleConnections()
	var output sync.Mutex
	emit := func(e event) {
		output.Lock()
		defer output.Unlock()
		data, err := json.Marshal(e)
		if err == nil {
			fmt.Println("DDH_HTTP_EVENT:" + string(data))
		}
	}
	listener, err := net.Listen("tcp", fmt.Sprintf("127.0.0.1:%d", *port))
	if err != nil {
		return err
	}
	server := &http.Server{Handler: newProxy(ca, transport, emit), ReadHeaderTimeout: 20 * time.Second, IdleTimeout: 90 * time.Second, MaxHeaderBytes: 1 << 20, ErrorLog: log.New(io.Discard, "", 0)}
	finished := make(chan error, 1)
	go func() { finished <- server.Serve(listener) }()
	emit(event{"kind": "ready", "message": "HTTP(S) proxy · GoProxy ready", "certificate": filepath.Join(*directory, "mitmproxy-ca-cert.cer")})
	stop := make(chan struct{})
	go func() { bufio.NewReader(os.Stdin).ReadString('\n'); close(stop) }()
	select {
	case err = <-finished:
		if err == http.ErrServerClosed {
			return nil
		}
		return err
	case <-stop:
	}
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	server.Shutdown(ctx)
	server.Close()
	return nil
}
func main() {
	if err := run(); err != nil {
		data, _ := json.Marshal(event{"kind": "unsupported", "message": "GoProxy: " + err.Error()})
		fmt.Println("DDH_HTTP_EVENT:" + string(data))
		os.Exit(1)
	}
}

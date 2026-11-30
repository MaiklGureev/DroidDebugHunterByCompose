package main

import (
	"bytes"
	"crypto"
	"crypto/rand"
	"crypto/rsa"
	"crypto/sha256"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/hex"
	"encoding/pem"
	"errors"
	"math/big"
	"os"
	"path/filepath"
	"time"
)

// Keep existing CA filenames and keys so already configured Android devices retain trust.
func loadCA(directory string) (tls.Certificate, string, error) {
	var pair tls.Certificate
	private := filepath.Join(directory, "mitmproxy-ca.pem")
	public := filepath.Join(directory, "mitmproxy-ca-cert.cer")
	data, err := os.ReadFile(private)
	if errors.Is(err, os.ErrNotExist) {
		for _, name := range []string{public, filepath.Join(directory, "mitmproxy-ca-cert.pem")} {
			if _, e := os.Stat(name); e == nil {
				return pair, "", errors.New("CA certificate exists without its private key; restore it or explicitly reset capture assets")
			}
		}
		key, e := rsa.GenerateKey(rand.Reader, 2048)
		if e != nil {
			return pair, "", e
		}
		serial, e := rand.Int(rand.Reader, new(big.Int).Lsh(big.NewInt(1), 128))
		if e != nil {
			return pair, "", e
		}
		template := &x509.Certificate{SerialNumber: serial, Subject: pkix.Name{CommonName: "DroidDebugHunter local debugging CA"}, NotBefore: time.Now().Add(-time.Hour), NotAfter: time.Now().AddDate(5, 0, 0), IsCA: true, BasicConstraintsValid: true, KeyUsage: x509.KeyUsageCertSign | x509.KeyUsageCRLSign | x509.KeyUsageDigitalSignature}
		der, e := x509.CreateCertificate(rand.Reader, template, template, &key.PublicKey, key)
		if e != nil {
			return pair, "", e
		}
		encoded, e := x509.MarshalPKCS8PrivateKey(key)
		if e != nil {
			return pair, "", e
		}
		data = append(pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: encoded}), pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der})...)
		if e = writeAtomic(private, data); e != nil {
			return pair, "", e
		}
	} else if err != nil {
		return pair, "", err
	}
	pair, err = tls.X509KeyPair(data, data)
	if err != nil {
		return pair, "", errors.New("invalid or mismatched CA certificate/private key; restore or explicitly reset capture assets")
	}
	cert, err := x509.ParseCertificate(pair.Certificate[0])
	if err != nil {
		return pair, "", err
	}
	if !cert.IsCA || time.Now().Before(cert.NotBefore) || !time.Now().Before(cert.NotAfter) {
		return pair, "", errors.New("CA is invalid or expired; explicitly reset capture assets and reinstall the CA on Android")
	}
	pair.Leaf = cert
	signer, ok := pair.PrivateKey.(crypto.Signer)
	if !ok {
		return pair, "", errors.New("unsupported CA key")
	}
	actual, _ := x509.MarshalPKIXPublicKey(signer.Public())
	expected, _ := x509.MarshalPKIXPublicKey(cert.PublicKey)
	if !bytes.Equal(actual, expected) {
		return pair, "", errors.New("CA key mismatch")
	}
	certificate := pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: cert.Raw})
	for _, name := range []string{public, filepath.Join(directory, "mitmproxy-ca-cert.pem")} {
		existing, e := os.ReadFile(name)
		if e == nil {
			block, _ := pem.Decode(existing)
			if block == nil || !bytes.Equal(block.Bytes, cert.Raw) {
				return pair, "", errors.New("public CA differs from its private key; restore or explicitly reset capture assets")
			}
		} else if !errors.Is(e, os.ErrNotExist) {
			return pair, "", e
		}
	}
	for _, name := range []string{public, filepath.Join(directory, "mitmproxy-ca-cert.pem")} {
		if e := writeAtomic(name, certificate); e != nil {
			return pair, "", e
		}
	}
	fingerprint := sha256.Sum256(cert.Raw)
	return pair, hex.EncodeToString(fingerprint[:]), nil
}

func writeAtomic(name string, data []byte) error {
	if current, err := os.ReadFile(name); err == nil && bytes.Equal(current, data) {
		return nil
	}
	if err := os.MkdirAll(filepath.Dir(name), 0700); err != nil {
		return err
	}
	file, err := os.CreateTemp(filepath.Dir(name), ".ddh-proxy-*")
	if err != nil {
		return err
	}
	defer os.Remove(file.Name())
	if err = file.Chmod(0600); err == nil {
		_, err = file.Write(data)
	}
	closeErr := file.Close()
	if err != nil {
		return err
	}
	if closeErr != nil {
		return closeErr
	}
	return os.Rename(file.Name(), name)
}

package main

import (
	"crypto/ecdh"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"os"
	"regexp"
	"strconv"
)

type wireGuardKeys struct {
	Server string `json:"server_key"`
	Client string `json:"client_key"`
}

func wireGuardKey() (string, error) {
	var key [32]byte
	if _, err := rand.Read(key[:]); err != nil {
		return "", err
	}
	key[0] &= 248
	key[31] = (key[31] & 127) | 64
	return base64.StdEncoding.EncodeToString(key[:]), nil
}

func wireGuardPublic(private string) (string, error) {
	data, err := base64.StdEncoding.DecodeString(private)
	if err != nil || len(data) != 32 {
		return "", errors.New("invalid WireGuard private key; restore keys or explicitly reset capture assets")
	}
	key, err := ecdh.X25519().NewPrivateKey(data)
	if err != nil {
		return "", errors.New("invalid WireGuard private key")
	}
	return base64.StdEncoding.EncodeToString(key.PublicKey().Bytes()), nil
}

func sha256Hex(data []byte) string {
	hash := sha256.Sum256(data)
	return hex.EncodeToString(hash[:])
}

// Match the existing mitmproxy key/config schema without importing its Python/native modules.
func prepareVPN(keysPath, configPath, metadataPath, endpoint, pkg string) (string, error) {
	if keysPath == "" || configPath == "" || metadataPath == "" {
		return "", errors.New("VPN key, config and metadata paths are required")
	}
	if !regexp.MustCompile(`^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)*$`).MatchString(pkg) {
		return "", errors.New("invalid Android package")
	}
	host, port, err := net.SplitHostPort(endpoint)
	n, numberErr := strconv.Atoi(port)
	if err != nil || numberErr != nil || n < 1024 || n > 65535 ||
		!(regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9.\-]*$`).MatchString(host) || net.ParseIP(host) != nil) {
		return "", errors.New("invalid VPN endpoint; use host:1024..65535")
	}
	data, err := os.ReadFile(keysPath)
	var keys wireGuardKeys
	if errors.Is(err, os.ErrNotExist) {
		for _, path := range []string{configPath, metadataPath} {
			if _, e := os.Stat(path); e == nil {
				return "", errors.New("VPN profile exists without its WireGuard keys; restore keys or explicitly reset capture assets")
			} else if !errors.Is(e, os.ErrNotExist) {
				return "", e
			}
		}
		keys.Server, err = wireGuardKey()
		if err != nil {
			return "", err
		}
		keys.Client, err = wireGuardKey()
		if err != nil {
			return "", err
		}
		data, err = json.MarshalIndent(keys, "", "  ")
		if err != nil {
			return "", err
		}
		if err = writeAtomic(keysPath, data); err != nil {
			return "", err
		}
	} else if err != nil {
		return "", err
	} else if json.Unmarshal(data, &keys) != nil {
		return "", errors.New("invalid WireGuard keys file; restore it or explicitly reset capture assets")
	}
	serverPublic, err := wireGuardPublic(keys.Server)
	if err != nil {
		return "", err
	}
	if _, err = wireGuardPublic(keys.Client); err != nil {
		return "", err
	}
	config := []byte(fmt.Sprintf("[Interface]\nIncludedApplications = %s\nPrivateKey = %s\nAddress = 10.0.0.1/32\nDNS = 10.0.0.53\n\n[Peer]\nPublicKey = %s\nAllowedIPs = 0.0.0.0/0, ::/0\nEndpoint = %s\n", pkg, keys.Client, serverPublic, endpoint))
	if err = writeAtomic(configPath, config); err != nil {
		return "", err
	}
	fingerprint := sha256Hex(config)
	metadata, err := json.MarshalIndent(map[string]any{"version": 1, "endpoint": endpoint, "package": pkg, "configSha256": fingerprint, "keysSha256": sha256Hex(data)}, "", "  ")
	if err != nil {
		return "", err
	}
	return fingerprint, writeAtomic(metadataPath, metadata)
}

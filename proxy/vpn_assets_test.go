package main

import (
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestWireGuardPublicRFC7748(t *testing.T) {
	private, _ := hex.DecodeString("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a")
	public, err := wireGuardPublic(base64.StdEncoding.EncodeToString(private))
	decoded, _ := base64.StdEncoding.DecodeString(public)
	if err != nil || hex.EncodeToString(decoded) != "8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a" {
		t.Fatalf("X25519 public key derivation failed: %v", err)
	}
}

func TestVPNAssetsReuseKeysAndMatchMetadata(t *testing.T) {
	dir := t.TempDir()
	keys := filepath.Join(dir, "keys.json")
	config := filepath.Join(dir, "DroidDebugHunter.conf")
	metadata := filepath.Join(dir, "metadata.json")
	hash, err := prepareVPN(keys, config, metadata, "[::1]:51820", "com.example.test")
	if err != nil {
		t.Fatal(err)
	}
	before, _ := os.ReadFile(keys)
	var keyPair wireGuardKeys
	json.Unmarshal(before, &keyPair)
	public, _ := wireGuardPublic(keyPair.Server)
	body, _ := os.ReadFile(config)
	if !strings.Contains(string(body), "PublicKey = "+public+"\n") || !strings.Contains(string(body), "PrivateKey = "+keyPair.Client+"\n") || !strings.Contains(string(body), "IncludedApplications = com.example.test\n") {
		t.Fatal("VPN profile does not match stored keys or selected package")
	}
	var info map[string]any
	m, _ := os.ReadFile(metadata)
	json.Unmarshal(m, &info)
	if hash != sha256Hex(body) || info["configSha256"] != hash || info["keysSha256"] != sha256Hex(before) {
		t.Fatal("profile metadata hashes differ")
	}
	if _, err = prepareVPN(keys, config, metadata, "127.0.0.1:51820", "com.example.other"); err != nil {
		t.Fatal(err)
	}
	after, _ := os.ReadFile(keys)
	if string(before) != string(after) {
		t.Fatal("existing WireGuard keys were replaced")
	}
}

func TestVPNAssetsRejectOrphanAndInvalidKeys(t *testing.T) {
	for _, orphan := range []string{"config", "metadata", "invalid-keys"} {
		t.Run(orphan, func(t *testing.T) {
			dir := t.TempDir()
			keys, config, metadata := filepath.Join(dir, "keys.json"), filepath.Join(dir, "config"), filepath.Join(dir, "metadata")
			path := filepath.Join(dir, orphan)
			if orphan == "invalid-keys" {
				path = keys
			}
			original := []byte("preserve existing file")
			os.WriteFile(path, original, 0600)
			if _, err := prepareVPN(keys, config, metadata, "localhost:51820", "com.example.app"); err == nil {
				t.Fatal("invalid assets were accepted")
			}
			data, _ := os.ReadFile(path)
			if string(data) != string(original) {
				t.Fatal("invalid existing asset was overwritten")
			}
		})
	}
}

func TestVPNAssetsRejectInjectionBeforeWriting(t *testing.T) {
	dir := t.TempDir()
	keys, config, metadata := filepath.Join(dir, "keys.json"), filepath.Join(dir, "config"), filepath.Join(dir, "metadata")
	for _, input := range [][2]string{{"localhost:51820\nDNS = attacker", "com.example.app"}, {"localhost:51820", "com.example.app\nExcludedApplications = victim"}, {"localhost:80", "com.example.app"}} {
		if _, err := prepareVPN(keys, config, metadata, input[0], input[1]); err == nil {
			t.Fatal("invalid endpoint/package accepted")
		}
		if _, err := os.Stat(keys); !os.IsNotExist(err) {
			t.Fatal("keys written before input validation")
		}
	}
}

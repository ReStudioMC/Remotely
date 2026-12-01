//go:build linux || darwin || windows

package main

import (
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/json"
	"encoding/pem"
	"errors"
	"net"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"time"

	"golang.org/x/crypto/acme"
)

const (
	managedDirectDirectory = "controller-direct-managed"
	directConfigFile       = "controller-direct.json"
	directCertificateFile  = "controller-direct.crt"
	directPrivateKeyFile   = "controller-direct.key"
	directCertificateLimit = 128 * 1024
	directRenewBefore      = 30 * 24 * time.Hour
	directOrderTimeout     = 140 * time.Second
)

var directDNSLabel = regexp.MustCompile(`^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$`)

type managedDirectConfig struct {
	Endpoint     string   `json:"endpoint"`
	BindAddress  string   `json:"bindAddress"`
	BindPort     int      `json:"bindPort"`
	Environment  string   `json:"environment"`
	WebOrigin    string   `json:"webOrigin"`
	WorkspaceIDs []string `json:"workspaceIds"`
}

type directCertificatePlan struct {
	managedDirectConfig
	Directory string `json:"acmeDirectory"`
}

func operatorDirectTLS(runtimeDir string) (bool, error) {
	for _, name := range []string{directConfigFile, directCertificateFile, directPrivateKeyFile} {
		_, err := os.Lstat(filepath.Join(runtimeDir, name))
		if err == nil {
			return true, nil
		}
		if !errors.Is(err, os.ErrNotExist) {
			return false, err
		}
	}
	return false, nil
}

func provisionDirectCertificate(discovery *controllerDiscovery, runtimeDir, environment string, enrollment []byte) (bool, error) {
	if operator, err := operatorDirectTLS(runtimeDir); err != nil || operator {
		return false, err
	}
	if err := controllerPrivateRoot(runtimeDir); err != nil {
		return false, err
	}
	directory := filepath.Join(runtimeDir, managedDirectDirectory)
	if len(enrollment) == 0 {
		if _, err := os.Lstat(filepath.Join(directory, directConfigFile)); err != nil {
			if errors.Is(err, os.ErrNotExist) {
				return false, nil
			}
			return false, err
		}
	}
	if err := controllerPrivateDirectory(directory); err != nil {
		return false, err
	}
	unlock, err := controllerFileLockWait(filepath.Join(directory, "certificate.lock"), false)
	if err != nil {
		return false, errors.New("Controller Certificate Setup Is Already Running Or Requires Recovery")
	}
	defer unlock()

	configPath := filepath.Join(directory, directConfigFile)
	stored, err := readManagedDirectConfig(configPath)
	if err != nil {
		return false, err
	}
	keyPath := filepath.Join(directory, directPrivateKeyFile)
	certPath := filepath.Join(directory, directCertificateFile)
	if stored != nil {
		name, err := directCertificateName(*stored, environment)
		if err != nil {
			return false, err
		}
		if len(enrollment) == 0 && certificateCurrent(certPath, keyPath, name) {
			return false, nil
		}
	}
	if len(enrollment) == 0 {
		enrollment, err = json.Marshal(struct {
			Environment string `json:"environment"`
		}{environment})
		if err != nil {
			return false, err
		}
	}
	ctx, cancel := context.WithTimeout(context.Background(), directOrderTimeout)
	defer cancel()
	var plan directCertificatePlan
	if err := controllerOwnerRequestContext(ctx, discovery, http.MethodPost, "/controller/direct/certificate-plan", bytes.NewReader(enrollment), &plan); err != nil {
		return false, err
	}
	name, err := directCertificateName(plan.managedDirectConfig, environment)
	if err != nil {
		return false, err
	}
	if stored != nil && (stored.Endpoint != plan.Endpoint || stored.BindAddress != plan.BindAddress || stored.BindPort != plan.BindPort || stored.WebOrigin != plan.WebOrigin) {
		return false, errors.New("Managed Controller Certificate Endpoint Changed")
	}
	if !verifiedACMEDirectory(plan.Directory) {
		return false, errors.New("Controller Certificate Authority Is Unavailable")
	}
	if !certificateCurrent(certPath, keyPath, name) {
		key, err := directCertificateKey(keyPath, true)
		if err != nil {
			return false, err
		}
		account, err := directCertificateKey(filepath.Join(directory, "account.key"), true)
		if err != nil {
			return false, err
		}
		chain, err := issueDirectCertificate(ctx, discovery, plan, name, account, key)
		if err != nil {
			return false, err
		}
		if operator, err := operatorDirectTLS(runtimeDir); err != nil || operator {
			return false, err
		}
		if err := writeManagedDirectFile(certPath, chain); err != nil {
			return false, err
		}
	}
	if stored == nil {
		config, err := json.Marshal(plan.managedDirectConfig)
		if err != nil {
			return false, err
		}
		if err := writeManagedDirectFile(configPath, config); err != nil {
			return false, err
		}
	}
	return true, nil
}

func readManagedDirectConfig(path string) (*managedDirectConfig, error) {
	if err := controllerSecretPath(path); err != nil {
		if errors.Is(err, os.ErrNotExist) {
			return nil, nil
		}
		return nil, err
	}
	raw, err := readControllerBytes(path, 16*1024)
	if err != nil {
		return nil, err
	}
	var config managedDirectConfig
	if err := json.Unmarshal(raw, &config); err != nil {
		return nil, errors.New("Managed Controller Certificate Configuration Requires Recovery")
	}
	return &config, nil
}

func directCertificateName(config managedDirectConfig, environment string) (string, error) {
	endpoint, err := url.Parse(config.Endpoint)
	if err != nil || endpoint.Scheme != "wss" || endpoint.EscapedPath() != "/controller/direct" || endpoint.User != nil || endpoint.RawQuery != "" || endpoint.Fragment != "" ||
		config.Environment != environment || net.ParseIP(config.BindAddress) == nil || config.BindPort < 1 || config.BindPort > 65535 || config.WorkspaceIDs == nil {
		return "", errors.New("Managed Controller Certificate Configuration Is Invalid")
	}
	origin, err := url.Parse(config.WebOrigin)
	if err != nil || origin.Scheme != "https" || origin.Hostname() == "" || origin.Path != "" || origin.User != nil || origin.RawQuery != "" || origin.Fragment != "" {
		return "", errors.New("Managed Controller Browser Origin Is Invalid")
	}
	name := endpoint.Hostname()
	if len(name) > 253 || !strings.Contains(name, ".") || net.ParseIP(name) != nil {
		return "", errors.New("Managed Controller Certificate Name Is Invalid")
	}
	for _, label := range strings.Split(name, ".") {
		if !directDNSLabel.MatchString(label) {
			return "", errors.New("Managed Controller Certificate Name Is Invalid")
		}
	}
	return name, nil
}

func verifiedACMEDirectory(directory string) bool {
	return directory == acme.LetsEncryptURL || directory == "https://acme-staging-v02.api.letsencrypt.org/directory"
}

func directCertificateKey(path string, create bool) (*ecdsa.PrivateKey, error) {
	pathErr := controllerSecretPath(path)
	if pathErr == nil {
		raw, err := readControllerBytes(path, 32*1024)
		if err != nil {
			return nil, err
		}
		defer clear(raw)
		block, tail := pem.Decode(raw)
		if block == nil || block.Type != "PRIVATE KEY" || len(bytes.TrimSpace(tail)) != 0 {
			return nil, errors.New("Managed Controller Certificate Key Requires Recovery")
		}
		defer clear(block.Bytes)
		parsed, err := x509.ParsePKCS8PrivateKey(block.Bytes)
		key, ok := parsed.(*ecdsa.PrivateKey)
		if err != nil || !ok || key.Curve != elliptic.P256() {
			return nil, errors.New("Managed Controller Certificate Key Requires Recovery")
		}
		return key, nil
	}
	if !create || !errors.Is(pathErr, os.ErrNotExist) {
		return nil, pathErr
	}
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		return nil, err
	}
	der, err := x509.MarshalPKCS8PrivateKey(key)
	if err != nil {
		return nil, err
	}
	defer clear(der)
	raw := pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: der})
	defer clear(raw)
	if err := writeManagedDirectFile(path, raw); err != nil {
		return nil, err
	}
	return key, nil
}

func certificateCurrent(certPath, keyPath, name string) bool {
	if err := controllerSecretPath(certPath); err != nil {
		return false
	}
	raw, err := readControllerBytes(certPath, directCertificateLimit)
	if err != nil {
		return false
	}
	block, _ := pem.Decode(raw)
	if block == nil || block.Type != "CERTIFICATE" {
		return false
	}
	key, err := directCertificateKey(keyPath, false)
	return err == nil && validDirectCertificate(block.Bytes, key, name, time.Now().Add(directRenewBefore))
}

func validDirectCertificate(der []byte, key *ecdsa.PrivateKey, name string, minExpiry time.Time) bool {
	leaf, err := x509.ParseCertificate(der)
	if err != nil || leaf.IsCA || time.Now().Before(leaf.NotBefore) || !leaf.NotAfter.After(minExpiry) || len(leaf.DNSNames) != 1 || leaf.DNSNames[0] != name {
		return false
	}
	public, ok := leaf.PublicKey.(*ecdsa.PublicKey)
	return ok && public.Equal(key.Public())
}

func issueDirectCertificate(ctx context.Context, discovery *controllerDiscovery, plan directCertificatePlan, name string, account, key *ecdsa.PrivateKey) ([]byte, error) {
	base, _ := url.Parse(plan.Directory)
	client := &acme.Client{Key: account, DirectoryURL: plan.Directory, HTTPClient: &http.Client{
		Timeout: 20 * time.Second,
		CheckRedirect: func(request *http.Request, previous []*http.Request) error {
			if len(previous) >= 3 || request.URL.Scheme != "https" || request.URL.Host != base.Host {
				return errors.New("Controller Certificate Authority Redirect Was Refused")
			}
			return nil
		},
	}}
	if _, err := client.Register(ctx, &acme.Account{}, acme.AcceptTOS); err != nil && !errors.Is(err, acme.ErrAccountAlreadyExists) {
		return nil, errors.New("Controller Certificate Account Could Not Be Registered")
	}
	order, err := client.AuthorizeOrder(ctx, acme.DomainIDs(name))
	if err != nil || len(order.AuthzURLs) != 1 {
		return nil, errors.New("Controller Certificate Order Could Not Be Created")
	}
	auth, err := client.GetAuthorization(ctx, order.AuthzURLs[0])
	if err != nil || auth.Identifier.Type != "dns" || auth.Identifier.Value != name || auth.Wildcard {
		return nil, errors.New("Controller Certificate Authorization Is Invalid")
	}
	if auth.Status != acme.StatusValid {
		if err := authorizeDirectCertificate(ctx, discovery, client, plan.Environment, name, auth); err != nil {
			return nil, err
		}
	}
	csr, err := x509.CreateCertificateRequest(rand.Reader, &x509.CertificateRequest{Subject: pkix.Name{CommonName: name}, DNSNames: []string{name}}, key)
	if err != nil {
		return nil, errors.New("Controller Certificate Request Could Not Be Created")
	}
	order, err = client.WaitOrder(ctx, order.URI)
	if err != nil {
		return nil, errors.New("Controller Certificate Order Did Not Become Ready")
	}
	chain, _, err := client.CreateOrderCert(ctx, order.FinalizeURL, csr, true)
	if err != nil || len(chain) == 0 || len(chain) > 10 || !validDirectCertificate(chain[0], key, name, time.Now().Add(time.Hour)) {
		return nil, errors.New("Controller Certificate Could Not Be Verified")
	}
	var encoded bytes.Buffer
	for _, der := range chain {
		if err := pem.Encode(&encoded, &pem.Block{Type: "CERTIFICATE", Bytes: der}); err != nil || encoded.Len() > directCertificateLimit {
			return nil, errors.New("Controller Certificate Chain Is Invalid")
		}
	}
	return encoded.Bytes(), nil
}

func authorizeDirectCertificate(ctx context.Context, discovery *controllerDiscovery, client *acme.Client, environment, name string, auth *acme.Authorization) error {
	if auth.Status != acme.StatusPending {
		return errors.New("Controller Certificate Challenge Is Unavailable")
	}
	for _, challenge := range auth.Challenges {
		if challenge.Type != "dns-01" {
			continue
		}
		record, err := client.DNS01ChallengeRecord(challenge.Token)
		if err != nil {
			return errors.New("Controller Certificate Challenge Is Invalid")
		}
		defer func() {
			cleanup, cancel := context.WithTimeout(context.Background(), 10*time.Second)
			defer cancel()
			_ = directCertificateChallenge(cleanup, discovery, environment, "cleanup", record)
		}()
		if err := directCertificateChallenge(ctx, discovery, environment, "publish", record); err != nil {
			return err
		}
		if err := waitDirectCertificateDNS(ctx, "_acme-challenge."+name, record); err != nil {
			return err
		}
		if _, err := client.Accept(ctx, challenge); err != nil {
			return errors.New("Controller Certificate Challenge Was Refused")
		}
		if _, err := client.WaitAuthorization(ctx, auth.URI); err != nil {
			return errors.New("Controller Certificate Challenge Could Not Be Verified")
		}
		return nil
	}
	return errors.New("Controller Certificate Challenge Is Unavailable")
}

func directCertificateChallenge(ctx context.Context, discovery *controllerDiscovery, environment, action, record string) error {
	raw, err := json.Marshal(struct {
		Environment string `json:"environment"`
		Action      string `json:"action"`
		Record      string `json:"record"`
	}{environment, action, record})
	if err != nil {
		return err
	}
	var reply struct{}
	return controllerOwnerRequestContext(ctx, discovery, http.MethodPost, "/controller/direct/certificate-challenge", bytes.NewReader(raw), &reply)
}

func waitDirectCertificateDNS(ctx context.Context, name, expected string) error {
	ctx, cancel := context.WithTimeout(ctx, 60*time.Second)
	defer cancel()
	ticker := time.NewTicker(3 * time.Second)
	defer ticker.Stop()
	for {
		query, stopQuery := context.WithTimeout(ctx, 3*time.Second)
		records, _ := net.DefaultResolver.LookupTXT(query, name)
		stopQuery()
		for _, record := range records {
			if record == expected {
				return nil
			}
		}
		select {
		case <-ctx.Done():
			return errors.New("Controller Certificate DNS Challenge Did Not Propagate")
		case <-ticker.C:
		}
	}
}

func writeManagedDirectFile(target string, raw []byte) error {
	file, err := os.CreateTemp(filepath.Dir(target), ".certificate-*")
	if err != nil {
		return err
	}
	defer os.Remove(file.Name())
	_, writeErr := file.Write(raw)
	syncErr := file.Sync()
	closeErr := file.Close()
	if err := errors.Join(writeErr, syncErr, closeErr); err != nil {
		return err
	}
	if err := controllerProtectNewPath(file.Name(), false); err != nil {
		return err
	}
	return replaceControllerFile(file.Name(), target)
}

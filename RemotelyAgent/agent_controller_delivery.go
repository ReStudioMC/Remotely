//go:build linux || darwin || windows

package main

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"path"
	"path/filepath"
	"strings"
	"time"
)

const controllerDeltaFormat = "jar-ranges-gzip-v1"
const controllerDeltaJARLimit int64 = 128 * 1024 * 1024
const controllerDeltaPatchLimit int64 = 8 * 1024 * 1024

type controllerDelivery struct {
	Environment string            `json:"environment"`
	Deltas      []controllerDelta `json:"deltas"`
}

type controllerDownload struct {
	URL    string `json:"url"`
	SHA256 string `json:"sha256"`
	Bytes  int64  `json:"bytes"`
}

type controllerDelta struct {
	controllerDownload
	Format     string `json:"format"`
	BaseSHA256 string `json:"baseSha256"`
	BaseBytes  int64  `json:"baseBytes"`
}

func installControllerDelivery(manifestPath, digest, encoded string) (map[string]string, error) {
	manifest, raw, err := readControllerModernManifest(manifestPath, digest)
	if err != nil {
		return nil, err
	}
	if err := verifyControllerInstaller(manifest); err != nil {
		return nil, err
	}
	root, err := controllerInstallRoot()
	if err != nil {
		return nil, err
	}
	if _, err := controllerUploadDirectory(root, manifestPath); err != nil {
		return nil, err
	}
	unlock, err := controllerFileLock(filepath.Join(root, "install.lock"))
	if err != nil {
		return nil, err
	}
	resident, err := reuseControllerPackage(root, digest, manifest, raw)
	unlock()
	if err != nil {
		return nil, err
	}
	if resident {
		result := installedControllerPackage(digest, manifest)
		result["delivery"] = "resident"
		return result, nil
	}
	transfer := map[string]string{"state": "TRANSFER_REQUIRED", "manifestSha256": digest}
	asset := controllerDownload{URL: manifest.Payload.URL, SHA256: manifest.Payload.SHA256, Bytes: manifest.Payload.Bytes}
	delivery, ok := decodeControllerDelivery(encoded, asset)
	if manifest.Payload.Format != "jar" || !ok {
		return transfer, nil
	}
	releases := filepath.Join(root, "releases")
	if err := controllerPrivateDirectory(releases); err != nil {
		return nil, err
	}
	temporary, err := controllerCreateTemporary(releases, ".delivery-")
	if err != nil {
		return nil, err
	}
	payloadPath := temporary.Name()
	defer os.Remove(payloadPath)
	defer temporary.Close()
	ctx, cancel := context.WithTimeout(context.Background(), 45*time.Second)
	defer cancel()
	client := controllerDeliveryClient(delivery.Environment)
	defer client.CloseIdleConnections()
	kind := "delta"
	if !fetchControllerDelta(ctx, root, client, delivery.Deltas, asset, temporary) {
		kind = "download"
		if err := temporary.Truncate(0); err != nil {
			return nil, err
		}
		if _, err := temporary.Seek(0, io.SeekStart); err != nil {
			return nil, err
		}
		if err := downloadControllerAsset(ctx, client, asset, temporary); err != nil {
			return transfer, nil
		}
	}
	if err := errors.Join(temporary.Sync(), temporary.Close()); err != nil {
		return nil, err
	}
	if err := controllerSecretPath(payloadPath); err != nil {
		return nil, err
	}
	payload, err := os.Lstat(payloadPath)
	if err != nil {
		return nil, err
	}
	result, err := commitControllerPackage(root, digest, payloadPath, payload, manifest, raw)
	if err != nil {
		return nil, err
	}
	result["delivery"] = kind
	return result, nil
}

func decodeControllerDelivery(encoded string, asset controllerDownload) (controllerDelivery, bool) {
	var delivery controllerDelivery
	if len(encoded) == 0 || len(encoded) > 12288 {
		return delivery, false
	}
	raw, err := base64.RawURLEncoding.Strict().DecodeString(encoded)
	if err != nil {
		return delivery, false
	}
	decoder := json.NewDecoder(bytes.NewReader(raw))
	decoder.DisallowUnknownFields()
	if decoder.Decode(&delivery) != nil || decoder.Decode(new(any)) != io.EOF || len(delivery.Deltas) > 3 ||
		!controllerContentAddress(asset, "controller.jar", delivery.Environment) {
		return delivery, false
	}
	deltas := delivery.Deltas[:0]
	for _, delta := range delivery.Deltas {
		if delta.Format == controllerDeltaFormat && controllerDigest(delta.BaseSHA256) && delta.BaseSHA256 != asset.SHA256 &&
			delta.BaseBytes > 0 && delta.BaseBytes <= controllerDeltaJARLimit && controllerDigest(delta.SHA256) &&
			delta.Bytes > 0 && delta.Bytes <= controllerDeltaPatchLimit && delta.Bytes <= asset.Bytes/2 && asset.Bytes <= controllerDeltaJARLimit &&
			controllerContentAddress(delta.controllerDownload, "controller.jar.delta", delivery.Environment) {
			deltas = append(deltas, delta)
		}
	}
	delivery.Deltas = deltas
	return delivery, true
}

func controllerContentAddress(asset controllerDownload, name, environment string) bool {
	location, err := url.Parse(asset.URL)
	return len(asset.URL) <= 2048 && err == nil && trustedControllerDownload(location, environment) && !location.ForceQuery &&
		location.RawQuery == "" && location.EscapedPath() == location.Path && path.Clean(location.Path) == location.Path &&
		strings.HasSuffix(location.Path, "/"+asset.SHA256+"/"+name)
}

func trustedControllerDownload(location *url.URL, environment string) bool {
	if location.Scheme != "https" || location.User != nil || location.Fragment != "" || location.Opaque != "" {
		return false
	}
	host := location.Hostname()
	if location.Host != host && location.Host != host+":443" {
		return false
	}
	switch environment {
	case "development":
		return host == "dev.restudiomc.net"
	case "production":
		const r2Suffix = ".r2.cloudflarestorage.com"
		if host == "restudiomc.net" {
			return true
		}
		account, found := strings.CutSuffix(host, r2Suffix)
		return found && len(account) == 32 && controllerDigest(account+account)
	default:
		return false
	}
}

func controllerDeliveryClient(environment string) *http.Client {
	return &http.Client{
		Transport: &http.Transport{
			Proxy:                 http.ProxyFromEnvironment,
			DialContext:           (&net.Dialer{Timeout: 3500 * time.Millisecond}).DialContext,
			TLSHandshakeTimeout:   5 * time.Second,
			ResponseHeaderTimeout: 5 * time.Second,
			DisableCompression:    true,
			ForceAttemptHTTP2:     true,
		},
		CheckRedirect: func(request *http.Request, previous []*http.Request) error {
			if len(previous) != 1 || request.Response == nil || request.Response.StatusCode != http.StatusFound || !trustedControllerDownload(request.URL, environment) {
				return errors.New("Controller Download Redirect Is Untrusted")
			}
			return nil
		},
	}
}

func downloadControllerAsset(ctx context.Context, client *http.Client, asset controllerDownload, output io.Writer) error {
	request, err := http.NewRequestWithContext(ctx, http.MethodGet, asset.URL, nil)
	if err != nil {
		return err
	}
	request.Header.Set("Accept-Encoding", "identity")
	response, err := client.Do(request)
	if err != nil {
		return err
	}
	defer response.Body.Close()
	encoding := response.Header.Get("Content-Encoding")
	if response.StatusCode != http.StatusOK || response.ContentLength >= 0 && response.ContentLength != asset.Bytes ||
		encoding != "" && !strings.EqualFold(encoding, "identity") {
		return errors.New("Controller Download Was Not Confirmed")
	}
	digest := sha256.New()
	count, err := io.Copy(io.MultiWriter(output, digest), io.LimitReader(response.Body, asset.Bytes+1))
	if err != nil {
		return err
	}
	if count != asset.Bytes || hex.EncodeToString(digest.Sum(nil)) != asset.SHA256 {
		return errors.New("Controller Download Does Not Match Its Published Identity")
	}
	return nil
}

//go:build linux || darwin || windows

package main

import (
	"archive/tar"
	"compress/gzip"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"path"
	"path/filepath"
	"runtime"
	"slices"
	"strings"
	"time"
)

const controllerJavaArchiveLimit int64 = 256 * 1024 * 1024
const controllerJavaExecutableLimit int64 = 128 * 1024 * 1024

type controllerJavaRequired struct {
	root     string
	manifest *controllerManifest
}

func (required *controllerJavaRequired) Error() string {
	return "Controller Requires Java 21. The Pinned Java Runtime Has Not Been Installed"
}

type controllerJavaAdmission struct {
	ArchiveSHA256 string `json:"archiveSha256"`
	JavaSHA256    string `json:"javaSha256"`
	JavaBytes     int64  `json:"javaBytes"`
}

type controllerJavaSource struct {
	ArchiveURL  string   `json:"archiveUrl"`
	JavaModules []string `json:"javaModules"`
}

func validateControllerJavaSource(manifest *controllerManifest) error {
	var provenance controllerJavaSource
	if err := json.Unmarshal([]byte(manifest.Java.Provenance), &provenance); err != nil {
		return errors.New("Controller Java Archive Provenance Is Invalid")
	}
	address, err := url.Parse(provenance.ArchiveURL)
	if err != nil || address.Scheme != "https" || address.Hostname() == "" || address.User != nil || address.Fragment != "" || address.RawQuery != "" {
		return errors.New("Controller Java Archive Requires A Pinned HTTPS URL")
	}
	if len(provenance.JavaModules) > 128 || !slices.Contains(provenance.JavaModules, "java.base") || !slices.IsSorted(provenance.JavaModules) {
		return errors.New("Controller Java Modules Are Invalid")
	}
	for index, module := range provenance.JavaModules {
		if !controllerToken(module) || !strings.HasPrefix(module, "java.") && !strings.HasPrefix(module, "jdk.") || index > 0 && provenance.JavaModules[index-1] == module {
			return errors.New("Controller Java Modules Are Invalid")
		}
	}
	manifest.javaSource = provenance
	return nil
}

func controllerJavaName() string {
	if runtime.GOOS == "windows" {
		return "java.exe"
	}
	return "java"
}

func controllerPinnedJavaPath(home string) string {
	if runtime.GOOS == "darwin" {
		home = filepath.Join(home, "Contents", "Home")
	}
	return filepath.Join(home, "bin", controllerJavaName())
}

func controllerJavaHome(root string, manifest *controllerManifest) string {
	return filepath.Join(root, "runtimes", "java-"+manifest.Java.ArchiveSHA256)
}

func verifyControllerPinnedJava(root string, manifest *controllerManifest) (string, string, int64, error) {
	home := controllerJavaHome(root, manifest)
	if _, err := os.Lstat(home); os.IsNotExist(err) {
		return "", "", 0, &controllerJavaRequired{root: root, manifest: manifest}
	} else if err != nil {
		return "", "", 0, err
	}
	if err := controllerPrivateRoot(home); err != nil {
		return "", "", 0, err
	}
	admitted := filepath.Join(home, ".admission.json")
	if err := controllerSecretPath(admitted); err != nil {
		return "", "", 0, err
	}
	raw, err := readControllerBytes(admitted, 4096)
	if err != nil {
		return "", "", 0, err
	}
	var admission controllerJavaAdmission
	if err := json.Unmarshal(raw, &admission); err != nil || admission.ArchiveSHA256 != manifest.Java.ArchiveSHA256 || !controllerDigest(admission.JavaSHA256) || admission.JavaBytes < 1 || admission.JavaBytes > controllerJavaExecutableLimit {
		return "", "", 0, errors.New("Controller Java Archive Admission Changed")
	}
	java := controllerPinnedJavaPath(home)
	if err := controllerPayloadMode(java, true, false); err != nil {
		return "", "", 0, err
	}
	if err := verifyControllerFile(java, admission.JavaSHA256, admission.JavaBytes); err != nil {
		return "", "", 0, err
	}
	return java, admission.JavaSHA256, admission.JavaBytes, nil
}

func findControllerHostJava(modules []string) (string, string, int64) {
	name := controllerJavaName()
	paths := make([]string, 0)
	if home := os.Getenv("JAVA_HOME"); filepath.IsAbs(home) {
		paths = append(paths, filepath.Join(home, "bin", name))
	}
	for _, directory := range filepath.SplitList(os.Getenv("PATH")) {
		if filepath.IsAbs(directory) {
			paths = append(paths, filepath.Join(directory, name))
		}
	}
	seen := make(map[string]bool)
	for _, candidate := range paths {
		java, err := filepath.EvalSymlinks(candidate)
		if err != nil || seen[java] || runtime.GOOS == "darwin" && java == "/usr/bin/java" {
			continue
		}
		seen[java] = true
		if java, digest, size, err := admitControllerJava(java, modules); err == nil {
			return java, digest, size
		}
	}
	return "", "", 0
}

func admitControllerJava(java string, modules []string) (string, string, int64, error) {
	if err := controllerSecurePath(java, false); err != nil {
		return "", "", 0, err
	}
	raw, err := readControllerBytes(java, controllerJavaExecutableLimit)
	if err != nil {
		return "", "", 0, err
	}
	environment, err := controllerHostEnvironment(java)
	if err != nil {
		return "", "", 0, err
	}
	return verifyControllerJava(java, controllerBytesDigest(raw), int64(len(raw)), environment, modules)
}

func controllerLegacyJavaHome(root, java string) string {
	bin := filepath.Dir(java)
	home := filepath.Dir(bin)
	name := filepath.Base(java)
	if filepath.Dir(home) == filepath.Join(root, "runtimes") && controllerDigest(filepath.Base(home)) && filepath.Base(bin) == "bin" &&
		(name == controllerJavaName() || runtime.GOOS == "windows" && name == "javaw.exe") {
		return home
	}
	return ""
}

func reuseControllerLegacyJava(root string, previous *controllerSelection, requiredModules []string) bool {
	home := controllerLegacyJavaHome(root, previous.JavaPath)
	if home == "" {
		return false
	}
	prior, _, err := readControllerModernManifest(filepath.Join(root, "releases", previous.ManifestSHA256, "manifest.json"), previous.ManifestSHA256)
	if err != nil {
		return false
	}
	if prior.Payload.Format == "zip" {
		if home != controllerRuntimePath(root, prior) {
			return false
		}
		if admitted, err := verifyControllerRuntime(root, prior); err != nil || !admitted {
			return false
		}
	}
	if controllerPayloadMode(previous.JavaPath, true, false) != nil || verifyControllerFile(previous.JavaPath, previous.JavaSHA256, previous.JavaBytes) != nil {
		return false
	}
	admitted := filepath.Join(home, ".admission.json")
	if controllerSecretPath(admitted) != nil {
		return false
	}
	raw, err := readControllerBytes(admitted, 16*1024*1024)
	var admission controllerRuntimeAdmission
	if err != nil || json.Unmarshal(raw, &admission) != nil || admission.SchemaVersion != 1 || admission.Identity != filepath.Base(home) {
		return false
	}
	release := filepath.Join(home, "release")
	stamp, err := controllerFileIdentity(release)
	if err != nil || admission.Files["release"] != stamp {
		return false
	}
	raw, err = readControllerBytes(release, 65536)
	after, stampErr := controllerFileIdentity(release)
	if err != nil || stampErr != nil || stamp != after {
		return false
	}
	for _, line := range strings.Split(string(raw), "\n") {
		if value, found := strings.CutPrefix(line, "MODULES="); found {
			modules := strings.Fields(strings.Trim(strings.TrimSpace(value), "\""))
			for _, required := range requiredModules {
				if !slices.Contains(modules, required) {
					return false
				}
			}
			return true
		}
	}
	return false
}

func prepareControllerReleaseJava(root, digest string) error {
	release := filepath.Join(root, "releases", digest)
	manifest, raw, err := readControllerModernManifest(filepath.Join(release, "manifest.json"), digest)
	if err != nil || manifest.Payload.Format != "jar" {
		return err
	}
	if err := verifyControllerRelease(release, manifest, raw); err != nil {
		return err
	}
	previous, err := readControllerSelection(root)
	if err != nil {
		return err
	}
	_, _, _, err = controllerReleaseJava(release, manifest, previous, "", "", 0)
	var missing *controllerJavaRequired
	if errors.As(err, &missing) {
		return missing.provision()
	}
	return err
}

func (required *controllerJavaRequired) provision() error {
	root, manifest := required.root, required.manifest
	home := controllerJavaHome(root, manifest)
	parent := filepath.Dir(home)
	if err := controllerPrivateDirectory(parent); err != nil {
		return err
	}
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Minute)
	defer cancel()
	var unlock func()
	for {
		var err error
		unlock, err = controllerFileLockWait(home+".lock", false)
		if err == nil {
			break
		}
		if !controllerFileLockBusy(err) {
			return err
		}
		select {
		case <-ctx.Done():
			return errors.New("Controller Java Installation Is Busy. Retry To Continue")
		case <-time.After(100 * time.Millisecond):
		}
	}
	defer unlock()
	var missing *controllerJavaRequired
	if _, _, _, err := verifyControllerPinnedJava(root, manifest); !errors.As(err, &missing) {
		return err
	}
	stage, err := os.MkdirTemp(parent, ".java-")
	if err != nil {
		return err
	}
	defer os.RemoveAll(stage)
	if err := controllerProtectNewPath(stage, true); err != nil {
		return err
	}
	archive, err := controllerCreateTemporary(stage, ".archive-")
	if err != nil {
		return err
	}
	defer archive.Close()
	if err := downloadControllerJava(ctx, archive, manifest); err != nil {
		return err
	}
	imagePath := filepath.Join(stage, "image")
	if err := controllerPrivateDirectory(imagePath); err != nil {
		return err
	}
	image, err := os.OpenRoot(imagePath)
	if err != nil {
		return err
	}
	if runtime.GOOS == "windows" {
		_, err = extractAgentArchiveFile(ctx, archive, "java.zip", image, ".", "zip", false, controllerJavaArchiveLimit*2, nil)
	} else {
		err = extractControllerJavaTar(ctx, archive, image)
	}
	if err := errors.Join(err, image.Close()); err != nil {
		return fmt.Errorf("Controller Java Archive Could Not Be Extracted: %w", err)
	}
	entries, err := os.ReadDir(imagePath)
	if err != nil || len(entries) != 1 || !entries[0].IsDir() {
		return errors.New("Controller Java Archive Must Contain One Runtime Directory")
	}
	stagedHome := filepath.Join(imagePath, entries[0].Name())
	if err := controllerProtectNewPath(stagedHome, true); err != nil {
		return err
	}
	_, digest, bytes, err := admitControllerJava(controllerPinnedJavaPath(stagedHome), manifest.javaSource.JavaModules)
	if err != nil {
		return err
	}
	admission := controllerJavaAdmission{ArchiveSHA256: manifest.Java.ArchiveSHA256, JavaSHA256: digest, JavaBytes: bytes}
	if err := writeControllerJSON(stagedHome, ".admission.json", admission); err != nil {
		return err
	}
	if err := os.Rename(stagedHome, home); err != nil {
		return err
	}
	return syncControllerDirectory(parent)
}

func downloadControllerJava(ctx context.Context, archive *os.File, manifest *controllerManifest) error {
	request, err := http.NewRequestWithContext(ctx, http.MethodGet, manifest.javaSource.ArchiveURL, nil)
	if err != nil {
		return err
	}
	client := &http.Client{CheckRedirect: func(request *http.Request, previous []*http.Request) error {
		if request.URL.Scheme != "https" || request.URL.User != nil || len(previous) >= 8 {
			return errors.New("Controller Java Archive HTTPS Redirect Is Invalid")
		}
		return nil
	}}
	response, err := client.Do(request)
	if err != nil {
		return fmt.Errorf("Controller Java Download Failed. Install Java 21 Or Retry: %w", err)
	}
	defer response.Body.Close()
	if response.StatusCode != http.StatusOK || response.ContentLength > controllerJavaArchiveLimit {
		return fmt.Errorf("Controller Java Download Failed (HTTP %d). Install Java 21 Or Retry", response.StatusCode)
	}
	digest := sha256.New()
	count, err := io.Copy(io.MultiWriter(archive, digest), io.LimitReader(response.Body, controllerJavaArchiveLimit+1))
	if err != nil {
		return err
	}
	if count == 0 || count > controllerJavaArchiveLimit || hex.EncodeToString(digest.Sum(nil)) != manifest.Java.ArchiveSHA256 {
		return errors.New("Controller Java Download Does Not Match Its Pinned Identity")
	}
	_, err = archive.Seek(0, io.SeekStart)
	return err
}

func extractControllerJavaTar(ctx context.Context, source io.Reader, root *os.Root) error {
	compressed, err := gzip.NewReader(source)
	if err != nil {
		return err
	}
	defer compressed.Close()
	archive := tar.NewReader(compressed)
	links := make(map[string]string)
	remaining := controllerJavaArchiveLimit * 2
	for count := 0; ; count++ {
		if err := ctx.Err(); err != nil {
			return err
		}
		entry, err := archive.Next()
		if err == io.EOF {
			break
		}
		if err != nil {
			return err
		}
		name := strings.TrimSuffix(strings.TrimPrefix(entry.Name, "./"), "/")
		if count >= 10000 || !controllerRelative(name) || entry.Size < 0 || entry.Size > remaining {
			return errors.New("Controller Java Archive Entry Is Invalid")
		}
		if entry.Typeflag == tar.TypeDir {
			if err := controllerMkdirAll(root, filepath.FromSlash(name)); err != nil {
				return err
			}
			continue
		}
		if err := controllerMkdirAll(root, filepath.FromSlash(path.Dir(name))); err != nil {
			return err
		}
		switch entry.Typeflag {
		case tar.TypeSymlink:
			top, _, _ := strings.Cut(name, "/")
			target := path.Clean(path.Join(path.Dir(name), entry.Linkname))
			if entry.Linkname == "" || path.IsAbs(entry.Linkname) || !controllerRelative(target) || !strings.HasPrefix(target, top+"/") {
				return errors.New("Controller Java Archive Link Escapes Its Runtime Directory")
			}
			if _, duplicate := links[name]; duplicate {
				return errors.New("Controller Java Archive Contains A Duplicate Link")
			}
			links[name] = entry.Linkname
		case tar.TypeReg, tar.TypeRegA:
			mode := os.FileMode(0600)
			if entry.Mode&0111 != 0 {
				mode = 0700
			}
			file, err := root.OpenFile(filepath.FromSlash(name), os.O_CREATE|os.O_EXCL|os.O_WRONLY, mode)
			if err != nil {
				return err
			}
			_, copyErr := copyAgentWithContext(ctx, file, archive, entry.Size)
			if err := errors.Join(copyErr, file.Sync(), file.Close()); err != nil {
				return err
			}
			remaining -= entry.Size
		default:
			return errors.New("Controller Java Archive Contains An Unsupported Entry")
		}
	}
	for name, target := range links {
		if _, err := root.Stat(filepath.FromSlash(path.Join(path.Dir(name), target))); err != nil {
			return err
		}
		if err := os.Symlink(target, filepath.Join(root.Name(), filepath.FromSlash(name))); err != nil {
			return err
		}
	}
	return nil
}

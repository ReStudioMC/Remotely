//go:build linux || darwin || windows

package main

import (
	"archive/zip"
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"runtime"
	"sort"
	"strings"
	"time"
)

const controllerManifestLimit = 4 * 1024 * 1024
const controllerPayloadLimit int64 = 2 * 1024 * 1024 * 1024

type controllerManifest struct {
	javaSource             controllerJavaSource
	runtimeFiles           []controllerRuntimeFile
	runtimeIdentity        string
	SchemaVersion          int    `json:"schemaVersion"`
	Product                string `json:"product"`
	ReleaseID              string `json:"releaseId"`
	BuildID                string `json:"buildId"`
	ProtocolVersion        int    `json:"protocolVersion"`
	MinimumProtocolVersion int    `json:"minimumProtocolVersion"`
	Target                 struct {
		OS   string `json:"os"`
		Arch string `json:"arch"`
	} `json:"target"`
	MainClass string `json:"mainClass"`
	Payload   struct {
		URL    string                  `json:"url"`
		SHA256 string                  `json:"sha256"`
		Bytes  int64                   `json:"bytes"`
		Format string                  `json:"format"`
		Files  []controllerPayloadFile `json:"files"`
	} `json:"payload"`
	Java struct {
		Major         int    `json:"major"`
		Executable    string `json:"executable"`
		ArchiveSHA256 string `json:"archiveSha256"`
		Provenance    string `json:"provenance"`
	} `json:"java"`
	Bootstrap struct {
		URL    string `json:"url"`
		SHA256 string `json:"sha256"`
		Bytes  int64  `json:"bytes"`
		Format string `json:"format"`
	} `json:"bootstrap"`
	Closure struct {
		Classes []string `json:"classes"`
		SHA256  string   `json:"sha256"`
	} `json:"closure"`
	Launch struct {
		Classpath []string `json:"classpath"`
	} `json:"launch"`
}

type controllerPayloadFile struct {
	Path       string `json:"path"`
	SHA256     string `json:"sha256"`
	Bytes      int64  `json:"bytes"`
	Executable bool   `json:"executable"`
}

type controllerStorageIdentity struct {
	Role         string `json:"role"`
	Path         string `json:"path"`
	MountPath    string `json:"mountPath"`
	VolumeGUID   string `json:"volumeGuid"`
	VolumeNT     string `json:"volumeNt"`
	VolumeSerial string `json:"volumeSerial"`
	FileID       string `json:"fileId"`
	FileSystem   string `json:"fileSystem"`
}

type controllerSelection struct {
	LaunchID       string                      `json:"launchId,omitempty"`
	Storage        []controllerStorageIdentity `json:"storage,omitempty"`
	SchemaVersion  int                         `json:"schemaVersion"`
	ManifestSHA256 string                      `json:"manifestSha256"`
	ReleaseID      string                      `json:"releaseId"`
	BuildID        string                      `json:"buildId"`
	ServiceID      string                      `json:"serviceId"`
	Epoch          string                      `json:"epoch"`
	Previous       string                      `json:"previous"`
	CommittedAt    string                      `json:"committedAt"`
	JavaPath       string                      `json:"javaPath"`
	JavaSHA256     string                      `json:"javaSha256"`
	JavaBytes      int64                       `json:"javaBytes"`
	JavaMode       string                      `json:"javaMode"`
}

type controllerRetirement struct {
	ActivationID     string `json:"activationId"`
	RecordSHA256     string `json:"recordSha256"`
	SchemaVersion    int    `json:"schemaVersion"`
	ServiceID        string `json:"serviceId"`
	Epoch            string `json:"epoch"`
	BuildID          string `json:"buildId"`
	ReleaseID        string `json:"releaseId"`
	ManifestSHA256   string `json:"manifestSha256"`
	OperationID      string `json:"operationId"`
	State            string `json:"state"`
	PendingEffects   int    `json:"pendingEffects"`
	RecoveryRequired bool   `json:"recoveryRequired"`
}

func cmdControllerInstall(args []string) {
	flags := flag.NewFlagSet("controller-install", flag.ContinueOnError)
	manifestPath := flags.String("manifest", "", "Authenticated manifest path")
	manifestDigest := flags.String("manifest-sha256", "", "Authenticated manifest SHA-256")
	payloadPath := flags.String("payload", "", "Uploaded package path")
	filesPath := flags.String("files", "", "Verified sparse package directory")
	download := flags.Bool("download", false, "Reuse or download an approved controller release")
	delivery := flags.String("delivery", "", "Approved published controller delivery metadata")
	if err := flags.Parse(args); err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(2)
	}
	var result map[string]string
	var err error
	if *download && *filesPath == "" && *payloadPath == "" {
		result, err = installControllerDelivery(*manifestPath, *manifestDigest, *delivery)
	} else if !*download && *delivery == "" && *filesPath != "" && *payloadPath == "" {
		result, err = installControllerFiles(*manifestPath, *manifestDigest, *filesPath)
	} else if !*download && *delivery == "" && *filesPath == "" && *payloadPath != "" {
		result, err = installController(*manifestPath, *manifestDigest, *payloadPath)
	} else {
		err = errors.New("Select One Controller Payload Source")
	}
	if err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
	if err := json.NewEncoder(os.Stdout).Encode(result); err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
}

func installController(manifestPath, manifestDigest, payloadPath string) (map[string]string, error) {
	manifest, raw, err := readControllerModernManifest(manifestPath, manifestDigest)
	if err != nil {
		return nil, err
	}
	if err := verifyControllerInstaller(manifest); err != nil {
		return nil, err
	}
	payload, err := os.Lstat(payloadPath)
	if err != nil && !errors.Is(err, os.ErrNotExist) {
		return nil, err
	}
	var root string
	if payload == nil {
		account, err := controllerAccount()
		if err != nil {
			return nil, err
		}
		root = filepath.Join(account.LocatorDirectory, "installation")
		if err := controllerPrivateRoot(root); err != nil {
			return nil, err
		}
	} else {
		if err := verifyControllerFile(payloadPath, manifest.Payload.SHA256, manifest.Payload.Bytes); err != nil {
			return nil, fmt.Errorf("Controller Package Is Invalid: %w", err)
		}
		root, err = controllerInstallRoot()
		if err != nil {
			return nil, err
		}
	}
	upload, err := controllerUploadDirectory(root, manifestPath)
	if err != nil {
		return nil, err
	}
	if filepath.Clean(payloadPath) != filepath.Join(upload, "payload."+manifest.Payload.Format) {
		return nil, errors.New("Controller Payload Upload Path Is Invalid")
	}
	return commitControllerPackage(root, manifestDigest, payloadPath, payload, manifest, raw)
}

func verifyControllerInstaller(manifest *controllerManifest) error {
	executable, err := os.Executable()
	if err != nil {
		return err
	}
	if err := verifyControllerFile(executable, manifest.Bootstrap.SHA256, manifest.Bootstrap.Bytes); err != nil {
		return fmt.Errorf("Installer Identity Is Invalid: %w", err)
	}
	return nil
}

func commitControllerPackage(root, manifestDigest, payloadPath string, payload os.FileInfo, manifest *controllerManifest, raw []byte) (map[string]string, error) {
	unlock, err := controllerFileLock(filepath.Join(root, "install.lock"))
	if err != nil {
		return nil, err
	}
	defer unlock()
	if payload != nil {
		if err := controllerSecurePath(payloadPath, false); err != nil {
			return nil, err
		}
		if !matchesControllerUpload(payloadPath, payload) {
			return nil, errors.New("Controller Package Upload Changed")
		}
	}
	releases := filepath.Join(root, "releases")
	if payload == nil {
		err = controllerPrivateRoot(releases)
	} else {
		err = controllerPrivateDirectory(releases)
	}
	if err != nil {
		return nil, err
	}
	resident, err := reuseControllerPackage(root, manifestDigest, manifest, raw)
	if err != nil {
		return nil, err
	}
	if resident {
		discardControllerUpload(payloadPath, payload)
		return installedControllerPackage(manifestDigest, manifest), nil
	}
	if payload == nil {
		return nil, errors.New("Controller Package Upload Is Missing")
	}
	stage, err := os.MkdirTemp(releases, ".install-")
	if err != nil {
		return nil, err
	}
	defer os.RemoveAll(stage)
	if err := controllerProtectNewPath(stage, true); err != nil {
		return nil, err
	}
	if manifest.Payload.Format == "jar" {
		if err := stageControllerFile(stage, payloadPath, manifest.Payload.Files[0]); err != nil {
			return nil, err
		}
	} else {
		resident, err := verifyControllerRuntime(root, manifest)
		if err != nil {
			return nil, err
		}
		if err := extractControllerPayload(stage, payloadPath, manifest, resident); err != nil {
			return nil, err
		}
		if err := admitControllerRuntime(root, stage, manifest); err != nil {
			return nil, err
		}
	}
	if err := writeControllerFile(filepath.Join(stage, "manifest.json"), raw, 0600); err != nil {
		return nil, err
	}
	if err := syncControllerDirectory(stage); err != nil {
		return nil, err
	}
	if err := verifyControllerRelease(stage, manifest, raw); err != nil {
		return nil, err
	}
	if err := os.Rename(stage, filepath.Join(releases, manifestDigest)); err != nil {
		return nil, err
	}
	if err := syncControllerDirectory(releases); err != nil {
		return nil, err
	}
	if err := publishControllerBootstrap(root, manifest); err != nil {
		return nil, err
	}
	discardControllerUpload(payloadPath, payload)
	return installedControllerPackage(manifestDigest, manifest), nil
}

func reuseControllerPackage(root, manifestDigest string, manifest *controllerManifest, raw []byte) (bool, error) {
	release := filepath.Join(root, "releases", manifestDigest)
	if _, err := os.Lstat(release); errors.Is(err, os.ErrNotExist) {
		return false, nil
	} else if err != nil {
		return false, err
	}
	if err := verifyControllerRelease(release, manifest, raw); err != nil {
		return false, err
	}
	if err := publishControllerBootstrap(root, manifest); err != nil {
		return false, err
	}
	return true, nil
}

func installedControllerPackage(manifestDigest string, manifest *controllerManifest) map[string]string {
	return map[string]string{"state": "INSTALLED", "manifestSha256": manifestDigest, "releaseId": manifest.ReleaseID, "buildId": manifest.BuildID}
}

func discardControllerUpload(path string, admitted os.FileInfo) {
	if admitted != nil && matchesControllerUpload(path, admitted) {
		_ = os.Remove(path)
	}
}

func matchesControllerUpload(path string, admitted os.FileInfo) bool {
	current, err := os.Lstat(path)
	return err == nil && os.SameFile(admitted, current) && admitted.Size() == current.Size() && admitted.ModTime().Equal(current.ModTime())
}

func readControllerManifest(path, expected string) (*controllerManifest, []byte, error) {
	if !controllerDigest(expected) {
		return nil, nil, errors.New("Authenticated Controller Manifest Identity Is Required")
	}
	raw, err := readControllerBytes(path, controllerManifestLimit)
	if err != nil {
		return nil, nil, err
	}
	actual := sha256.Sum256(raw)
	if hex.EncodeToString(actual[:]) != expected {
		return nil, nil, errors.New("Controller Manifest Identity Changed")
	}
	var manifest controllerManifest
	decoder := json.NewDecoder(bytes.NewReader(raw))
	decoder.DisallowUnknownFields()
	if err := decoder.Decode(&manifest); err != nil {
		return nil, nil, err
	}
	if err := decoder.Decode(new(any)); err != io.EOF {
		return nil, nil, errors.New("Controller Manifest Has Trailing Data")
	}
	if err := validateControllerManifest(&manifest); err != nil {
		return nil, nil, err
	}
	return &manifest, raw, nil
}

func validateControllerManifest(manifest *controllerManifest) error {
	arch := map[string]string{"amd64": "x64", "arm64": "arm64"}[runtime.GOARCH]
	if manifest.SchemaVersion != 1 || manifest.Product != "restudio-controller" || arch == "" || manifest.Target.OS != runtime.GOOS || manifest.Target.Arch != arch {
		return errors.New("Controller Package Does Not Match This Platform")
	}
	if !controllerToken(manifest.ReleaseID) || !controllerToken(manifest.BuildID) || manifest.MainClass != "restudio.rebase.process.ManagedProcessControllerMain" {
		return errors.New("Controller Release Identity Is Invalid")
	}
	if manifest.ProtocolVersion < 1 || manifest.MinimumProtocolVersion < 1 || manifest.MinimumProtocolVersion > manifest.ProtocolVersion {
		return errors.New("Controller Protocol Is Invalid")
	}
	if (manifest.Payload.Format != "zip" && manifest.Payload.Format != "jar") || manifest.Payload.Bytes < 1 || manifest.Payload.Bytes > controllerPayloadLimit || !controllerDigest(manifest.Payload.SHA256) {
		return errors.New("Controller Payload Is Invalid")
	}
	java := "runtime/bin/java"
	if runtime.GOOS == "windows" {
		java += ".exe"
	}
	if manifest.Java.Major != 21 || !controllerDigest(manifest.Java.ArchiveSHA256) || strings.TrimSpace(manifest.Java.Provenance) == "" {
		return errors.New("Controller Java Runtime Is Invalid")
	}
	if manifest.Payload.Format == "jar" {
		if manifest.Java.Executable != "" || len(manifest.Payload.Files) != 1 || len(manifest.Launch.Classpath) != 1 || manifest.Launch.Classpath[0] != "controller.jar" {
			return errors.New("Portable Controller Package Is Invalid")
		}
		file := manifest.Payload.Files[0]
		if file.Path != "controller.jar" || file.Executable || file.Bytes != manifest.Payload.Bytes || file.SHA256 != manifest.Payload.SHA256 {
			return errors.New("Portable Controller JAR Identity Changed")
		}
		if err := validateControllerJavaSource(manifest); err != nil {
			return err
		}
	} else if manifest.Java.Executable != java && (manifest.Target.OS != "windows" || manifest.Java.Executable != "runtime/bin/javaw.exe") {
		return errors.New("Controller Java Runtime Is Invalid")
	}
	if manifest.Bootstrap.Format != "raw" || !controllerDigest(manifest.Bootstrap.SHA256) || manifest.Bootstrap.Bytes < 1 || manifest.Bootstrap.Bytes > 128*1024*1024 {
		return errors.New("Controller Installer Identity Is Invalid")
	}
	if len(manifest.Payload.Files) == 0 || len(manifest.Payload.Files) > 100000 || len(manifest.Launch.Classpath) == 0 || len(manifest.Launch.Classpath) > 128 || !controllerDigest(manifest.Closure.SHA256) || len(manifest.Closure.Classes) == 0 {
		return errors.New("Controller Dependency Closure Is Invalid")
	}
	classes := append([]string(nil), manifest.Closure.Classes...)
	sort.Strings(classes)
	if strings.Join(classes, "\n") != strings.Join(manifest.Closure.Classes, "\n") || controllerBytesDigest([]byte(strings.Join(classes, "\n")+"\n")) != manifest.Closure.SHA256 {
		return errors.New("Controller Class Closure Identity Changed")
	}
	for index, class := range classes {
		if class == "" || strings.ContainsAny(class, "\r\n/\\") || index > 0 && class == classes[index-1] {
			return errors.New("Controller Class Closure Is Ambiguous")
		}
	}
	files := make(map[string]controllerPayloadFile)
	total := int64(0)
	for _, file := range manifest.Payload.Files {
		if !controllerRelative(file.Path) || !controllerDigest(file.SHA256) || file.Bytes < 0 || file.Bytes > controllerPayloadLimit || strings.EqualFold(file.Path, "manifest.json") {
			return errors.New("Controller Payload Entry Is Invalid")
		}
		key := strings.ToLower(file.Path)
		if _, duplicate := files[key]; duplicate {
			return errors.New("Controller Payload Contains Ambiguous Paths")
		}
		files[key] = file
		total += file.Bytes
		if total > controllerPayloadLimit {
			return errors.New("Controller Expanded Package Is Too Large")
		}
	}
	if manifest.Payload.Format == "zip" {
		if file, found := files[strings.ToLower(java)]; !found || !file.Executable {
			return errors.New("Controller Java Executable Is Missing")
		}
	}
	for _, entry := range manifest.Launch.Classpath {
		file, found := files[strings.ToLower(entry)]
		if !controllerRelative(entry) || !strings.HasSuffix(entry, ".jar") || !found || file.Path != entry {
			return errors.New("Controller Classpath Is Invalid")
		}
	}
	return nil
}

func extractControllerPayload(stage, archive string, manifest *controllerManifest, residentRuntime bool) error {
	input, err := os.Open(archive)
	if err != nil {
		return err
	}
	defer input.Close()
	info, err := input.Stat()
	if err != nil {
		return err
	}
	reader, err := zip.NewReader(input, info.Size())
	if err != nil {
		return err
	}
	files := make(map[string]controllerPayloadFile)
	directories := make(map[string]bool)
	for _, file := range manifest.Payload.Files {
		files[file.Path] = file
		for parent := filepath.ToSlash(filepath.Dir(file.Path)); parent != "."; parent = filepath.ToSlash(filepath.Dir(parent)) {
			directories[parent] = true
		}
	}
	seen := make(map[string]bool)
	root, err := os.OpenRoot(stage)
	if err != nil {
		return err
	}
	defer root.Close()
	for _, entry := range reader.File {
		name := strings.TrimSuffix(entry.Name, "/")
		if entry.Mode().Type() != 0 && entry.Mode().Type() != os.ModeDir {
			return errors.New("Controller Archive Contains A Link Or Special File")
		}
		if !controllerRelative(name) || seen[strings.ToLower(name)] {
			return errors.New("Controller Archive Contains Ambiguous Paths")
		}
		seen[strings.ToLower(name)] = true
		if entry.FileInfo().IsDir() {
			if !directories[name] {
				return errors.New("Controller Archive Contains An Unlisted Directory")
			}
			if residentRuntime && (name == "runtime" || strings.HasPrefix(name, "runtime/")) {
				continue
			}
			if err := controllerMkdirAll(root, filepath.FromSlash(name)); err != nil {
				return err
			}
			continue
		}
		file, found := files[name]
		if !found || !entry.Mode().IsRegular() || entry.UncompressedSize64 != uint64(file.Bytes) {
			return errors.New("Controller Archive Contains An Unlisted Or Unsafe File")
		}
		write := !residentRuntime || !strings.HasPrefix(name, "runtime/")
		if write {
			if err := controllerMkdirAll(root, filepath.FromSlash(filepath.Dir(name))); err != nil {
				return err
			}
		}
		source, err := entry.Open()
		if err != nil {
			return err
		}
		mode := os.FileMode(0600)
		if file.Executable {
			mode = 0700
		}
		var output *os.File
		var destination io.Writer = io.Discard
		if write {
			output, err = root.OpenFile(filepath.FromSlash(name), os.O_CREATE|os.O_EXCL|os.O_WRONLY, mode)
			if err != nil {
				source.Close()
				return err
			}
			destination = output
		}
		digest := sha256.New()
		count, copyErr := io.Copy(io.MultiWriter(destination, digest), io.LimitReader(source, file.Bytes+1))
		closeSource := source.Close()
		var syncErr, closeOutput error
		if output != nil {
			syncErr = output.Sync()
			closeOutput = output.Close()
		}
		if copyErr != nil {
			return copyErr
		}
		if closeSource != nil {
			return closeSource
		}
		if syncErr != nil {
			return syncErr
		}
		if closeOutput != nil {
			return closeOutput
		}
		if count != file.Bytes || hex.EncodeToString(digest.Sum(nil)) != file.SHA256 {
			return errors.New("Controller Archive File Identity Changed")
		}
		if write {
			if err := controllerSecurePath(filepath.Join(stage, filepath.FromSlash(name)), false); err != nil {
				return err
			}
		}
		delete(files, name)
	}
	if len(files) != 0 {
		return errors.New("Controller Archive Is Incomplete")
	}
	return nil
}

func verifyControllerRelease(release string, manifest *controllerManifest, raw []byte) error {
	defer controllerPhase("release.verify")()
	if err := controllerSecurePath(release, true); err != nil {
		return err
	}
	stored, err := readControllerBytes(filepath.Join(release, "manifest.json"), controllerManifestLimit)
	if err != nil || !bytes.Equal(stored, raw) {
		return errors.New("Installed Controller Manifest Changed")
	}
	expected := map[string]bool{"manifest.json": true}
	directories := make(map[string]bool)
	root := filepath.Dir(filepath.Dir(release))
	resident, err := verifyControllerRuntime(root, manifest)
	if err != nil {
		return err
	}
	if !resident {
		return errors.New("Controller Runtime Is Not Admitted")
	}
	for _, file := range manifest.Payload.Files {
		if strings.HasPrefix(file.Path, "runtime/") {
			continue
		}
		if err := controllerPayloadMode(filepath.Join(release, filepath.FromSlash(file.Path)), file.Executable, false); err != nil {
			return err
		}
		if err := verifyControllerFile(filepath.Join(release, filepath.FromSlash(file.Path)), file.SHA256, file.Bytes); err != nil {
			return err
		}
		expected[file.Path] = true
		for parent := filepath.ToSlash(filepath.Dir(file.Path)); parent != "."; parent = filepath.ToSlash(filepath.Dir(parent)) {
			directories[parent] = true
		}
	}
	return filepath.WalkDir(release, func(path string, entry os.DirEntry, failure error) error {
		if failure != nil {
			return failure
		}
		if path == release {
			return nil
		}
		if entry.Type()&os.ModeSymlink != 0 {
			return errors.New("Installed Controller Contains A Link")
		}
		relative, err := filepath.Rel(release, path)
		if err != nil {
			return err
		}
		if entry.IsDir() {
			if !directories[filepath.ToSlash(relative)] {
				return errors.New("Installed Controller Contains Unlisted Directories")
			}
			return controllerSecurePath(path, true)
		}
		if !expected[filepath.ToSlash(relative)] {
			return errors.New("Installed Controller Contains Unlisted Files")
		}
		return controllerSecurePath(path, false)
	})
}

func verifyControllerFile(path, expected string, size int64) error {
	defer controllerPhase("file.hash")()
	input, err := os.Open(path)
	if err != nil {
		return err
	}
	defer input.Close()
	before, err := input.Stat()
	if err != nil {
		return err
	}
	if !before.Mode().IsRegular() || before.Size() != size {
		return errors.New("Controller File Shape Changed")
	}
	digest := sha256.New()
	count, err := io.Copy(digest, io.LimitReader(input, size+1))
	if err != nil {
		return err
	}
	after, err := input.Stat()
	if err != nil {
		return err
	}
	current, err := os.Lstat(path)
	if err != nil {
		return err
	}
	if count != size || !os.SameFile(before, after) || !os.SameFile(after, current) || before.ModTime() != after.ModTime() || after.Size() != size || hex.EncodeToString(digest.Sum(nil)) != expected {
		return errors.New("Controller File Identity Changed")
	}
	return nil
}

func readControllerBytes(path string, limit int64) ([]byte, error) {
	info, err := os.Lstat(path)
	if err != nil {
		return nil, err
	}
	if !info.Mode().IsRegular() || info.Size() > limit {
		return nil, errors.New("Controller File Is Invalid")
	}
	input, err := os.Open(path)
	if err != nil {
		return nil, err
	}
	defer input.Close()
	opened, err := input.Stat()
	if err != nil || !os.SameFile(info, opened) {
		return nil, errors.New("Controller File Changed Before Read")
	}
	raw, err := io.ReadAll(io.LimitReader(input, limit+1))
	if err != nil {
		return nil, err
	}
	if int64(len(raw)) > limit {
		return nil, errors.New("Controller File Is Too Large")
	}
	return raw, nil
}

func writeControllerFile(path string, raw []byte, mode os.FileMode) error {
	file, err := controllerCreateFile(path, mode)
	if err != nil {
		return err
	}
	_, writeErr := file.Write(raw)
	syncErr := file.Sync()
	closeErr := file.Close()
	if writeErr != nil {
		return writeErr
	}
	if syncErr != nil {
		return syncErr
	}
	if closeErr != nil {
		return closeErr
	}
	return controllerSecurePath(path, false)
}

func controllerInstallRoot() (string, error) {
	defer controllerPhase("install.root")()
	account, err := controllerAccount()
	if err != nil {
		return "", err
	}
	unlock, err := controllerAccountLock(account)
	if err != nil {
		return "", err
	}
	defer unlock()
	if err := controllerAccountPrepare(account); err != nil {
		return "", err
	}
	root := filepath.Join(account.LocatorDirectory, "installation")
	if err := controllerPrivateDirectory(root); err != nil {
		return "", err
	}
	if err := controllerPrivateRoot(root); err != nil {
		return "", err
	}
	return root, nil
}

func lockControllerInstallation(account *controllerAccountIdentity, root string) (func(), func(), error) {
	timeout := 10 * time.Second
	if runtime.GOOS == "windows" {
		timeout = 30 * time.Second
	}
	deadline := time.Now().Add(timeout)
	path := filepath.Join(root, "install.lock")
	for {
		gate, err := controllerAccountLock(account)
		if err != nil {
			return nil, nil, err
		}
		install, err := controllerFileLockWait(path, false)
		if err == nil {
			return gate, install, nil
		}
		gate()
		if !controllerFileLockBusy(err) {
			return nil, nil, err
		}
		if time.Now().After(deadline) {
			return nil, nil, errors.New("Controller Installation Is Busy")
		}
		time.Sleep(50 * time.Millisecond)
	}
}

func controllerPrivateDirectory(path string) error {
	err := os.Mkdir(path, 0700)
	if err == nil {
		return controllerProtectNewPath(path, true)
	}
	if !errors.Is(err, os.ErrExist) {
		return err
	}
	return controllerSecurePath(path, true)
}

func controllerMkdirAll(root *os.Root, relative string) error {
	if relative == "." {
		return nil
	}
	current := ""
	for _, part := range strings.Split(filepath.ToSlash(relative), "/") {
		current = filepath.Join(current, part)
        if err := root.Mkdir(current, 0700); err == nil {
            if err := controllerProtectNewPath(filepath.Join(root.Name(), current), true); err != nil { return err }
        } else if !errors.Is(err, os.ErrExist) {
            return err
        }
		info, err := root.Lstat(current)
		if err != nil {
			return err
		}
		if !info.IsDir() || info.Mode()&os.ModeSymlink != 0 {
			return errors.New("Controller Package Parent Is Invalid")
		}
	}
	return nil
}

func controllerDigest(value string) bool {
	if len(value) != 64 {
		return false
	}
	for _, character := range value {
		if !strings.ContainsRune("0123456789abcdef", character) {
			return false
		}
	}
	return true
}

func controllerToken(value string) bool {
	if len(value) < 1 || len(value) > 128 {
		return false
	}
	for _, character := range value {
		if !strings.ContainsRune("abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789._-", character) {
			return false
		}
	}
	return true
}

func controllerRelative(value string) bool {
	if value == "" || len(value) > 4096 || strings.HasPrefix(value, "/") || strings.ContainsAny(value, "\\:*?\"<>|") {
		return false
	}
	for _, character := range value {
		if character < 32 || character > 126 {
			return false
		}
	}
	for _, part := range strings.Split(value, "/") {
		if part == "" || part == "." || part == ".." || strings.TrimRight(part, ". ") != part {
			return false
		}
		base := strings.ToUpper(strings.SplitN(part, ".", 2)[0])
		if base == "CON" || base == "PRN" || base == "AUX" || base == "NUL" || len(base) == 4 && (strings.HasPrefix(base, "COM") || strings.HasPrefix(base, "LPT")) && base[3] >= '0' && base[3] <= '9' {
			return false
		}
	}
	return true
}

func controllerClasspath(release string, manifest *controllerManifest) string {
	paths := make([]string, 0, len(manifest.Launch.Classpath))
	for _, path := range manifest.Launch.Classpath {
		paths = append(paths, filepath.Join(release, filepath.FromSlash(path)))
	}
	return strings.Join(paths, string(os.PathListSeparator))
}

func controllerReleaseFiles(manifest *controllerManifest) []string {
	paths := make([]string, 0, len(manifest.Payload.Files))
	for _, file := range manifest.Payload.Files {
		paths = append(paths, file.Path)
	}
	sort.Strings(paths)
	return paths
}

func controllerNow() string { return time.Now().UTC().Format(time.RFC3339Nano) }

func controllerUploadDirectory(root, manifestPath string) (string, error) {
	if !filepath.IsAbs(manifestPath) || filepath.Clean(manifestPath) != manifestPath {
		return "", errors.New("Controller Upload Path Is Not Canonical")
	}
	stage := filepath.Dir(manifestPath)
	request := filepath.Base(stage)
	account, err := controllerAccount()
	if err != nil {
		return "", err
	}
	remote := controllerStagingDirectory(account)
	local := filepath.Join(account.LocatorDirectory, "installation", "uploads")
	if root != filepath.Join(account.LocatorDirectory, "installation") || filepath.Base(manifestPath) != "manifest.json" || filepath.Dir(stage) != remote && filepath.Dir(stage) != local || !controllerActivationPattern.MatchString(request) {
		return "", errors.New("Controller Upload Directory Does Not Match Its Account Authority")
	}
	if err := controllerPrivateRoot(stage); err != nil {
		return "", err
	}
	return stage, nil
}

func publishControllerBootstrap(root string, manifest *controllerManifest) error {
	parent := filepath.Join(root, "bootstrap")
	if err := controllerPrivateDirectory(parent); err != nil {
		return err
	}
	name := "bootstrap-" + manifest.Bootstrap.SHA256
	if runtime.GOOS == "windows" {
		name += ".exe"
	}
	target := filepath.Join(parent, name)
	if _, err := os.Lstat(target); err == nil {
		if err := controllerSecurePath(target, false); err != nil {
			return err
		}
		return verifyControllerFile(target, manifest.Bootstrap.SHA256, manifest.Bootstrap.Bytes)
	} else if !os.IsNotExist(err) {
		return err
	}
	executable, err := os.Executable()
	if err != nil {
		return err
	}
	input, err := os.Open(executable)
	if err != nil {
		return err
	}
	defer input.Close()
	output, err := controllerCreateTemporary(parent, ".bootstrap-")
	if err != nil {
		return err
	}
	path := output.Name()
	defer os.Remove(path)
	count, copyErr := io.Copy(output, io.LimitReader(input, manifest.Bootstrap.Bytes+1))
	syncErr := output.Sync()
	closeErr := output.Close()
	if copyErr != nil {
		return copyErr
	}
	if syncErr != nil {
		return syncErr
	}
	if closeErr != nil {
		return closeErr
	}
	if count != manifest.Bootstrap.Bytes {
		return errors.New("Controller Bootstrap Size Changed")
	}
	if err := controllerPayloadMode(path, true, true); err != nil {
		return err
	}
	if err := verifyControllerFile(path, manifest.Bootstrap.SHA256, manifest.Bootstrap.Bytes); err != nil {
		return err
	}
	if err := os.Rename(path, target); err != nil {
		return err
	}
	return syncControllerDirectory(parent)
}

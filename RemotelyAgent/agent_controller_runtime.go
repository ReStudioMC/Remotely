//go:build linux || darwin || windows

package main

import (
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"os"
	"path/filepath"
	"sort"
	"strings"
)

type controllerRuntimeFile struct {
	Path string `json:"path"`
	SHA256 string `json:"sha256"`
	Bytes int64 `json:"bytes"`
	Executable bool `json:"executable"`
}

type controllerRuntimeAdmission struct {
	SchemaVersion int `json:"schemaVersion"`
	Identity string `json:"identity"`
	Files map[string]string `json:"files"`
}

func controllerRuntimeFiles(manifest *controllerManifest) []controllerRuntimeFile {
	if manifest.runtimeFiles != nil { return manifest.runtimeFiles }
	files := make([]controllerRuntimeFile, 0)
	for _, file := range manifest.Payload.Files {
		if strings.HasPrefix(file.Path, "runtime/") { files = append(files, controllerRuntimeFile{Path:strings.TrimPrefix(file.Path,"runtime/"),SHA256:file.SHA256,Bytes:file.Bytes,Executable:file.Executable}) }
	}
	sort.Slice(files, func(left, right int) bool { return files[left].Path < files[right].Path })
	manifest.runtimeFiles = files
	raw, _ := json.Marshal(files)
	manifest.runtimeIdentity = controllerBytesDigest(raw)
	return files
}

func controllerRuntimeIdentity(manifest *controllerManifest) string {
	controllerRuntimeFiles(manifest)
	return manifest.runtimeIdentity
}

func controllerRuntimePath(root string, manifest *controllerManifest) string {
	return filepath.Join(root,"runtimes",controllerRuntimeIdentity(manifest))
}

func verifyControllerRuntime(root string, manifest *controllerManifest) (bool,error) {
	if manifest.Payload.Format == "jar" { return true,nil }
	defer controllerPhase("runtime.verify")()
	cache := controllerRuntimePath(root, manifest)
	if _, err := os.Lstat(cache); os.IsNotExist(err) { return false,nil } else if err != nil { return false,err }
	if err := controllerSecurePath(cache,true); err != nil { return false,err }
	admissionPath := filepath.Join(cache,".admission.json")
	raw, err := readControllerBytes(admissionPath,16*1024*1024)
	if err != nil { return false,err }
	if err := controllerSecretPath(admissionPath); err != nil { return false,err }
	var admission controllerRuntimeAdmission
	if err := json.Unmarshal(raw,&admission); err != nil { return false,err }
	if admission.SchemaVersion != 1 || admission.Identity != controllerRuntimeIdentity(manifest) || len(admission.Files) != len(controllerRuntimeFiles(manifest)) { return false,errors.New("Controller Runtime Admission Is Invalid") }
	changed := false
	expected := map[string]bool{".admission.json":true}
	directories := make(map[string]bool)
	for _, file := range controllerRuntimeFiles(manifest) {
		expected[file.Path] = true
		for parent := filepath.ToSlash(filepath.Dir(file.Path)); parent != "."; parent = filepath.ToSlash(filepath.Dir(parent)) { directories[parent] = true }
		path := filepath.Join(cache,filepath.FromSlash(file.Path))
		stamp, err := controllerFileIdentity(path)
		if err != nil { return false,err }
		if admission.Files[file.Path] != stamp {
			if err := controllerSecurePath(path,false); err != nil { return false,err }
			if err := controllerPayloadMode(path,file.Executable,false); err != nil { return false,err }
			if err := verifyControllerFile(path,file.SHA256,file.Bytes); err != nil { return false,errors.New("Admitted Controller Runtime Changed. Preserve It For Owner Recovery") }
			after, err := controllerFileIdentity(path)
			if err != nil { return false,err }
			if after != stamp { return false,errors.New("Controller Runtime Changed During Admission") }
			admission.Files[file.Path] = after
			changed = true
		}
	}
	entries := 0
	if err := filepath.WalkDir(cache,func(path string, entry os.DirEntry, failure error) error {
		if failure != nil { return failure }
		if path == cache { return nil }
		entries++
		if entries > 200000 { return errors.New("Controller Runtime Directory Is Too Large") }
		relative, err := filepath.Rel(cache,path)
		if err != nil { return err }
		if entry.Type()&os.ModeSymlink != 0 { return errors.New("Admitted Controller Runtime Contains A Link") }
		if entry.IsDir() { if !directories[filepath.ToSlash(relative)] { return errors.New("Admitted Controller Runtime Contains An Unlisted Directory") }; return controllerSecurePath(path,true) }
		if !expected[filepath.ToSlash(relative)] { return errors.New("Admitted Controller Runtime Contains An Unlisted File") }
		return nil
	}); err != nil { return false,err }
	if changed { if err := writeControllerJSON(cache,".admission.json",admission); err != nil { return false,err } }
	return true,nil
}

func admitControllerRuntime(root, stage string, manifest *controllerManifest) error {
	resident, err := verifyControllerRuntime(root,manifest)
	if err != nil { return err }
	staged := filepath.Join(stage,"runtime")
	if resident { return os.RemoveAll(staged) }
	cacheParent := filepath.Join(root,"runtimes")
	if err := controllerPrivateDirectory(cacheParent); err != nil { return err }
	admission := controllerRuntimeAdmission{SchemaVersion:1,Identity:controllerRuntimeIdentity(manifest),Files:make(map[string]string)}
	for _, file := range controllerRuntimeFiles(manifest) {
		path := filepath.Join(staged,filepath.FromSlash(file.Path))
		if err := verifyControllerFile(path,file.SHA256,file.Bytes); err != nil { return err }
		stamp, err := controllerFileIdentity(path)
		if err != nil { return err }
		admission.Files[file.Path] = stamp
	}
	if err := writeControllerJSON(staged,".admission.json",admission); err != nil { return err }
	if err := os.Rename(staged,controllerRuntimePath(root,manifest)); err != nil { return err }
	return syncControllerDirectory(cacheParent)
}

func cmdControllerPlan(args []string) {
	flags := flag.NewFlagSet("controller-plan",flag.ContinueOnError)
	path := flags.String("manifest","","Authenticated manifest path")
	digest := flags.String("manifest-sha256","","Authenticated manifest identity")
	if err := flags.Parse(args); err != nil { fmt.Fprintln(os.Stderr,err); os.Exit(2) }
	manifest, _, err := readControllerModernManifest(*path,*digest)
	if err != nil { fmt.Fprintln(os.Stderr,err); os.Exit(1) }
	if err = requireControllerInstallerOwner(); err == nil {
		err = preflightControllerHostBroker("")
	}
	if err != nil {
		var unavailable *controllerHostUnavailable
		if errors.As(err, &unavailable) {
			err = writeControllerResult(map[string]string{"state": "UNAVAILABLE", "capability": unavailable.Capability, "detail": unavailable.Detail})
			if err == nil {
				return
			}
		}
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
	root, err := controllerInstallRoot()
	if err != nil { fmt.Fprintln(os.Stderr,err); os.Exit(1) }
	unlock, err := controllerFileLock(filepath.Join(root,"install.lock"))
	if err != nil { fmt.Fprintln(os.Stderr,err); os.Exit(1) }
	defer unlock()
	resident, err := verifyControllerRuntime(root,manifest)
	if err != nil { fmt.Fprintln(os.Stderr,err); os.Exit(1) }
	if resident {
		stage, err := controllerUploadDirectory(root,*path)
		if err != nil { fmt.Fprintln(os.Stderr,err); os.Exit(1) }
		if err := controllerSecurePath(stage,true); err != nil { fmt.Fprintln(os.Stderr,err); os.Exit(1) }
		files := filepath.Join(stage,"files")
		if err := controllerPrivateDirectory(files); err != nil { fmt.Fprintln(os.Stderr,err); os.Exit(1) }
		for _, entry := range manifest.Payload.Files {
			if strings.HasPrefix(entry.Path,"runtime/") { continue }
			if err := controllerCreateStartupParents(filepath.Join(files,filepath.FromSlash(entry.Path))); err != nil { fmt.Fprintln(os.Stderr,err); os.Exit(1) }
			if err := controllerPrepareUploadFile(filepath.Join(files,filepath.FromSlash(entry.Path))); err != nil { fmt.Fprintln(os.Stderr,err); os.Exit(1) }
		}
	}
	_, releaseErr := os.Lstat(filepath.Join(root, "releases", *digest))
	if releaseErr != nil && !errors.Is(releaseErr, os.ErrNotExist) { fmt.Fprintln(os.Stderr, releaseErr); os.Exit(1) }
	if err := json.NewEncoder(os.Stdout).Encode(map[string]any{
		"state": "PLANNED", "runtimeResident": resident, "runtimeId": controllerRuntimeIdentity(manifest), "manifestSha256": *digest,
		"releaseResident": releaseErr == nil, "deliveryVersion": 1, "liveUpdateVersion": 1,
	}); err != nil { fmt.Fprintln(os.Stderr,err); os.Exit(1) }
}

func installControllerFiles(manifestPath, digest, source string) (map[string]string,error) {
	manifest, raw, err := readControllerModernManifest(manifestPath,digest)
	if err != nil { return nil,err }
	if err := verifyControllerInstaller(manifest); err != nil { return nil,err }
	root, err := controllerInstallRoot()
	if err != nil { return nil,err }
	upload, err := controllerUploadDirectory(root,manifestPath)
	if err != nil { return nil,err }
	if filepath.Clean(source) != filepath.Join(upload,"files") { return nil,errors.New("Controller Sparse Upload Path Is Invalid") }
	unlock, err := controllerFileLock(filepath.Join(root,"install.lock"))
	if err != nil { return nil,err }
	defer unlock()
	resident, err := verifyControllerRuntime(root,manifest)
	if err != nil { return nil,err }
	if !resident { return nil,errors.New("Controller Runtime Admission Changed Before Installation") }
	if err := controllerSecurePath(source,true); err != nil { return nil,err }
	releases := filepath.Join(root,"releases")
	if err := controllerPrivateDirectory(releases); err != nil { return nil,err }
	release := filepath.Join(releases,digest)
	if _, err := os.Lstat(release); err == nil {
		if err := verifyControllerRelease(release,manifest,raw); err != nil { return nil,err }
		if err := publishControllerBootstrap(root,manifest); err != nil { return nil,err }
		for _, file := range manifest.Payload.Files {
			if strings.HasPrefix(file.Path, "runtime/") {
				continue
			}
			path := filepath.Join(source, filepath.FromSlash(file.Path))
			admitted, err := os.Lstat(path)
			if err == nil && controllerSecurePath(path, false) == nil && verifyControllerFile(path, file.SHA256, file.Bytes) == nil {
				discardControllerUpload(path, admitted)
			}
		}
		return installedControllerPackage(digest, manifest),nil
	} else if !os.IsNotExist(err) { return nil,err }
	stage, err := os.MkdirTemp(releases,".install-")
	if err != nil { return nil,err }
	defer os.RemoveAll(stage)
	if err := controllerProtectNewPath(stage,true); err != nil { return nil,err }
	for _, file := range manifest.Payload.Files {
		if strings.HasPrefix(file.Path,"runtime/") { continue }
		from := filepath.Join(source,filepath.FromSlash(file.Path))
		if err := stageControllerFile(stage, from, file); err != nil { return nil,err }
	}
	if err := writeControllerFile(filepath.Join(stage,"manifest.json"),raw,0600); err != nil { return nil,err }
	if err := verifyControllerRelease(stage,manifest,raw); err != nil { return nil,err }
	if err := syncControllerDirectory(stage); err != nil { return nil,err }
	if err := os.Rename(stage,release); err != nil { return nil,err }
	if err := syncControllerDirectory(releases); err != nil { return nil,err }
	if err := publishControllerBootstrap(root,manifest); err != nil { return nil,err }
	return installedControllerPackage(digest, manifest),nil
}

func stageControllerFile(stage, source string, file controllerPayloadFile) error {
	if err := controllerSecurePath(source, false); err != nil {
		return err
	}
	if err := verifyControllerFile(source, file.SHA256, file.Bytes); err != nil {
		return err
	}
	target := filepath.Join(stage, filepath.FromSlash(file.Path))
	if err := controllerCreateStartupParents(target); err != nil {
		return err
	}
	if err := moveControllerPayload(source, target); err != nil {
		return err
	}
	if err := controllerPayloadMode(target, file.Executable, true); err != nil {
		return err
	}
	output, err := os.OpenFile(target, os.O_RDWR, 0)
	if err != nil {
		return err
	}
	return errors.Join(output.Sync(), output.Close())
}

package main

import (
	"bytes"
	"encoding/xml"
	"errors"
	"os"
	"path/filepath"
	"strings"
)

func startControllerUpdateWorker(root, executable, operation string, args []string) error {
	unlock, err := lockControllerUpdateWorkerLaunch(root, executable, operation, args)
	if err != nil {
		return err
	}
	defer unlock()
	domain := controllerDarwinDomain()
	if _, err := runControllerHostCommand("/bin/launchctl", "print", domain); err != nil {
		return controllerUnavailable("DARWIN_USER_DOMAIN", "A Persistent Launchd User Domain Is Required For The Controller Update")
	}
	name := controllerUpdateWorkerName(root)
	job := domain + "/" + name
	contents := controllerUpdateWorkerPlist(name, root, executable, args)
	target := filepath.Join(root, "update-worker-"+controllerBytesDigest(contents)+".plist")
	pid, loaded, probe := controllerDarwinJobState(job)
	if probe == nil {
		if err := verifyControllerUpdateWorkerPlist(root, loaded); err != nil {
			return err
		}
		if loaded == target {
			if pid != 0 {
				return nil
			}
			_, err := runControllerHostCommand("/bin/launchctl", "kickstart", job)
			return err
		}
		if pid != 0 {
			return errors.New("Another Controller Update Worker Is Still Running")
		}
		if _, err := runControllerHostCommand("/bin/launchctl", "bootout", job); err != nil {
			return controllerBrokerFailure(err)
		}
		_ = os.Remove(loaded)
	} else if !strings.Contains(probe.Error(), `Could not find service "`+name+`"`) {
		return controllerBrokerFailure(probe)
	}
	if err := verifyControllerUpdateWorkerPlist(root, target); os.IsNotExist(err) {
		if err := writeControllerStartupFile(target, contents, nil); err != nil {
			return err
		}
	} else if err != nil {
		return err
	}
	if _, err := runControllerHostCommand("/bin/launchctl", "enable", job); err != nil {
		return controllerBrokerFailure(err)
	}
	if _, err := runControllerHostCommand("/bin/launchctl", "bootstrap", domain, target); err != nil {
		return controllerBrokerFailure(err)
	}
	return nil
}

func verifyControllerUpdateWorkerPlist(root, path string) error {
	name := filepath.Base(path)
	digest := strings.TrimSuffix(strings.TrimPrefix(name, "update-worker-"), ".plist")
	if !controllerDigest(digest) || path != filepath.Join(root, "update-worker-"+digest+".plist") {
		return errors.New("Existing Launchd Update Job Is Not Owned By This Controller")
	}
	contents, err := readControllerBytes(path, 65536)
	if err != nil {
		return err
	}
	if err := controllerSecurePath(path, false); err != nil {
		return err
	}
	if controllerBytesDigest(contents) != digest {
		return errors.New("Controller Update Launchd Definition Changed")
	}
	return nil
}

func controllerUpdateWorkerPlist(name, directory, executable string, args []string) []byte {
	var document bytes.Buffer
	document.WriteString(`<?xml version="1.0" encoding="UTF-8"?><plist version="1.0"><dict><key>Label</key><string>`)
	_ = xml.EscapeText(&document, []byte(name))
	document.WriteString(`</string><key>ProgramArguments</key><array>`)
	for _, arg := range append([]string{executable}, args...) {
		document.WriteString("<string>")
		_ = xml.EscapeText(&document, []byte(arg))
		document.WriteString("</string>")
	}
	document.WriteString(`</array><key>WorkingDirectory</key><string>`)
	_ = xml.EscapeText(&document, []byte(directory))
	document.WriteString(`</string><key>RunAtLoad</key><true/><key>KeepAlive</key><false/><key>ProcessType</key><string>Background</string></dict></plist>`)
	return document.Bytes()
}

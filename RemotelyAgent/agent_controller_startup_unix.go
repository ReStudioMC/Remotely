//go:build linux || darwin

package main

import (
	"bytes"
	"encoding/xml"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"runtime"
	"strings"
)

func controllerSystemdDirectory(home string) string {
	return filepath.Join(home, ".config", "systemd", "user")
}

func registerControllerStartup(root string, selected *controllerSelection, java string, arguments []string, directory string, login bool) error {
	previous, err := readControllerStartupReceipt(root)
	if err != nil { return err }
	if previous != nil && previous.ServiceID != "" && previous.ServiceID != selected.ServiceID { return errors.New("Controller Startup Service Identity Changed") }
	home, err := controllerAccountHome()
	if err != nil { return err }
	runtimeDir, err := controllerRuntimeDirectory(root)
	if err != nil { return err }
	name := controllerStartupName(root)
	var target, kind string
	var contents []byte
	if runtime.GOOS == "linux" {
		kind = "systemd-user"
		target = filepath.Join(controllerSystemdDirectory(home), name+".service")
		contents = controllerSystemdStartup(java, arguments, directory, controllerBrokerLog(runtimeDir), controllerJavaLibraryPath(root, java))
	} else if runtime.GOOS == "darwin" {
		kind = "launch-agent"
		target = filepath.Join(root,"startup",name+".plist")
		if login || previous != nil && previous.Policy == "USER_LOGIN" { target = filepath.Join(home,"Library","LaunchAgents",name+".plist") }
		var body bytes.Buffer
		body.WriteString("<?xml version=\"1.0\" encoding=\"UTF-8\"?><!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" \"http://www.apple.com/DTDs/PropertyList-1.0.dtd\"><plist version=\"1.0\"><dict><key>Label</key><string>"+name+"</string><key>ProgramArguments</key><array>")
		for _, argument := range append([]string{java}, arguments...) { body.WriteString("<string>"); xml.EscapeText(&body, []byte(argument)); body.WriteString("</string>") }
		body.WriteString("</array><key>WorkingDirectory</key><string>"); xml.EscapeText(&body, []byte(directory)); body.WriteString("</string><key>AbandonProcessGroup</key><true/><key>RunAtLoad</key><true/><key>KeepAlive</key><dict><key>SuccessfulExit</key><false/></dict></dict></plist>\n")
		contents = bytes.Replace(body.Bytes(),[]byte("</dict></plist>"),[]byte("<key>StandardOutPath</key><string>"+controllerXMLText(controllerBrokerLog(runtimeDir))+"</string><key>StandardErrorPath</key><string>"+controllerXMLText(controllerBrokerLog(runtimeDir))+"</string></dict></plist>"),1)
	} else { return errors.New("Controller User Startup Is Unavailable On This Host") }
	if err := controllerCreateStartupParents(target); err != nil { return err }
	if previous != nil && previous.Kind != kind { return errors.New("Controller Startup Route Changed") }
	fileOwner := previous
	if previous != nil && previous.Target != target {
		if kind != "launch-agent" || previous.Policy == "USER_LOGIN" { return errors.New("Controller Startup Route Changed") }
		old, err := readControllerBytes(previous.Target,65536)
		if err != nil || controllerBytesDigest(old) != previous.SHA256 { return errors.New("Controller Startup Route Requires Owner Recovery") }
		fileOwner = nil
	}
	if err := writeControllerJSON(root,"startup.pending.json",map[string]any{"schemaVersion":1,"state":"PREPARED","serviceId":selected.ServiceID,"manifestSha256":selected.ManifestSHA256,"target":target,"kind":kind,"previous":previous,"next":contents}); err != nil { return err }
	if err := writeControllerStartupFile(target, contents, fileOwner); err != nil { return err }
	if runtime.GOOS == "linux" {
		if _, err := runControllerHostCommand("/usr/bin/systemctl", "--user", "daemon-reload"); err != nil {
			return restoreControllerStartupFile(target, previous, contents, err)
		}
		if login {
			if _, err := runControllerHostCommand("/usr/bin/systemctl", "--user", "enable", name+".service"); err != nil { return restoreControllerStartupFile(target, fileOwner, contents, err) }
		}
	}
	receipt := controllerStartupReceipt{SchemaVersion:1, ServiceID:selected.ServiceID, Target:target, Kind:kind, SHA256:controllerBytesDigest(contents), Contents:contents, ManifestSHA256:selected.ManifestSHA256,Policy:controllerStartupPolicy(login,previous),CommandSHA256:controllerCommandIdentity(java,arguments,directory)}
	if kind == "launch-agent" { receipt.LoadedTarget = target; if previous != nil && previous.LoadedTarget != "" { receipt.LoadedTarget = previous.LoadedTarget } }
	if err := writeControllerJSON(root, "startup.json", receipt); err != nil {
		return fmt.Errorf("Controller Startup Was Written But Its Receipt Requires Recovery: %w", err)
	}
	return writeControllerJSON(root,"startup.pending.json",map[string]any{"schemaVersion":1,"state":"SETTLED","serviceId":selected.ServiceID,"target":target,"sha256":receipt.SHA256})
}

func restoreControllerStartupFile(path string, previous *controllerStartupReceipt, written []byte, cause error) error {
	current, err := readControllerBytes(path, 65536)
	if err != nil || !bytes.Equal(current, written) { return fmt.Errorf("Controller Startup Recovery Is Pending: %w", cause) }
	if previous == nil {
		if err := os.Remove(path); err != nil { return fmt.Errorf("Controller Startup Recovery Is Pending: %w", cause) }
	} else {
		currentReceipt := &controllerStartupReceipt{Target:path, SHA256:controllerBytesDigest(written)}
		if err := writeControllerStartupFile(path, previous.Contents, currentReceipt); err != nil { return fmt.Errorf("Controller Startup Recovery Is Pending: %w", cause) }
	}
	return cause
}

func controllerSystemdStartup(java string, arguments []string, directory, log, libraries string) []byte {
	parts := []string{controllerSystemdCommandQuote(java)}
	for _, argument := range arguments { parts = append(parts, controllerSystemdCommandQuote(argument)) }
	contents := "[Unit]\nDescription=Remotely Controller\n\n[Service]\nType=exec\nExecStart="+strings.Join(parts," ")+"\nWorkingDirectory="+controllerSystemdPath(directory)+"\nStandardOutput=append:"+controllerSystemdPath(log)+"\nStandardError=append:"+controllerSystemdPath(log)+"\n"
	if libraries != "" { contents += "Environment="+controllerSystemdQuote("LD_LIBRARY_PATH="+libraries)+"\n" }
	return []byte(contents+"Restart=on-failure\nRestartSec=3\nKillMode=process\nTimeoutStopSec=210\n\n[Install]\nWantedBy=default.target\n")
}

func controllerSystemdPath(value string) string {
	return strings.ReplaceAll(value, "%", "%%")
}

func controllerSystemdQuote(value string) string {
	value = strings.ReplaceAll(value, "%", "%%")
	value = strings.ReplaceAll(value, "\\", "\\\\")
	value = strings.ReplaceAll(value, "\"", "\\\"")
	return "\""+value+"\""
}

func controllerSystemdCommandQuote(value string) string {
	return controllerSystemdQuote(strings.ReplaceAll(value, "$", "$$"))
}

func controllerXMLText(value string) string {
	var output bytes.Buffer
	xml.EscapeText(&output,[]byte(value))
	return output.String()
}

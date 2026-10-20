package main

import (
	"bytes"
	"encoding/xml"
    "encoding/binary"
    "unicode/utf16"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"syscall"

	"golang.org/x/sys/windows"
)

func registerControllerStartup(root string, selected *controllerSelection, java string, arguments []string, directory string, login bool) error {
	previous, err := readControllerStartupReceipt(root)
	if err != nil { return err }
	user, err := windows.GetCurrentProcessToken().GetTokenUser()
	if err != nil { return err }
	name := "\\"+controllerStartupName(root)
    var session uint32
    if err := windows.ProcessIdToSessionId(windows.GetCurrentProcessId(), &session); err != nil { return err }
    logon := "S4U"
    if session != 0 { logon = "InteractiveToken" }
	systemDirectory, err := windows.GetSystemDirectory()
	if err != nil { return err }
	scheduler := filepath.Join(systemDirectory, "schtasks.exe")
	existing, queryErr := runControllerHostCommand(scheduler, "/Query", "/TN", name, "/XML")
	if queryErr == nil {
		if previous == nil || previous.ServiceID != "" && previous.ServiceID != selected.ServiceID || previous.Kind != "windows-user-task" || previous.Target != name || previous.SHA256 != controllerBytesDigest(existing) {
			return errors.New("Existing User Task Is Not Owned By This Controller")
		}
	} else if previous != nil { return errors.New("Controller Startup Task Requires Owner Recovery") }
	var document bytes.Buffer
	document.WriteString("<?xml version=\"1.0\" encoding=\"UTF-16\"?><Task version=\"1.4\" xmlns=\"http://schemas.microsoft.com/windows/2004/02/mit/task\"><RegistrationInfo><Description>Remotely Controller</Description></RegistrationInfo>")
	if login || previous != nil && previous.Policy == "USER_LOGIN" {
		document.WriteString("<Triggers><LogonTrigger><Enabled>true</Enabled><UserId>")
	xml.EscapeText(&document, []byte(user.User.Sid.String()))
	document.WriteString("</UserId></LogonTrigger></Triggers>")
	}
	document.WriteString("<Principals><Principal id=\"Owner\"><UserId>")
	xml.EscapeText(&document, []byte(user.User.Sid.String()))
	document.WriteString("</UserId><LogonType>"+logon+"</LogonType><RunLevel>LeastPrivilege</RunLevel></Principal></Principals><Settings><MultipleInstancesPolicy>IgnoreNew</MultipleInstancesPolicy><DisallowStartIfOnBatteries>false</DisallowStartIfOnBatteries><StopIfGoingOnBatteries>false</StopIfGoingOnBatteries><StartWhenAvailable>true</StartWhenAvailable><AllowHardTerminate>false</AllowHardTerminate><ExecutionTimeLimit>PT0S</ExecutionTimeLimit><RestartOnFailure><Interval>PT1M</Interval><Count>3</Count></RestartOnFailure></Settings><Actions Context=\"Owner\"><Exec><Command>")
	xml.EscapeText(&document, []byte(java))
	document.WriteString("</Command><Arguments>")
	quoted := make([]string, len(arguments))
	for index, argument := range arguments { quoted[index] = syscall.EscapeArg(argument) }
	xml.EscapeText(&document, []byte(strings.Join(quoted," ")))
	document.WriteString("</Arguments><WorkingDirectory>")
	xml.EscapeText(&document, []byte(directory))
	document.WriteString("</WorkingDirectory></Exec></Actions></Task>\n")
    units := utf16.Encode([]rune(document.String()))
    contents := make([]byte, 2+len(units)*2)
    contents[0], contents[1] = 0xff, 0xfe
    for index, unit := range units { binary.LittleEndian.PutUint16(contents[2+index*2:], unit) }
	temporary, err := os.CreateTemp(root, ".startup-*.xml")
	if err != nil { return err }
	path := temporary.Name()
	defer os.Remove(path)
	if _, err := temporary.Write(contents); err != nil { temporary.Close(); return err }
	if err := temporary.Sync(); err != nil { temporary.Close(); return err }
	if err := temporary.Close(); err != nil { return err }
	if err := controllerProtectNewPath(path, false); err != nil { return err }
	if err := writeControllerJSON(root,"startup.pending.json",map[string]any{"schemaVersion":1,"state":"PREPARED","serviceId":selected.ServiceID,"manifestSha256":selected.ManifestSHA256,"target":name,"kind":"windows-user-task","previous":previous,"next":contents}); err != nil { return err }
	command := []string{"/Create", "/TN", name, "/XML", path}
	if previous != nil { command = append(command, "/F") }
	if _, err := runControllerHostCommand(scheduler, command...); err != nil { return err }
	registered, err := runControllerHostCommand(scheduler, "/Query", "/TN", name, "/XML")
	if err != nil { return errors.New("Controller Task Was Written But Its Registration Receipt Requires Recovery") }
	receipt := controllerStartupReceipt{SchemaVersion:1,ServiceID:selected.ServiceID,Target:name,Kind:"windows-user-task",SHA256:controllerBytesDigest(registered),Contents:registered,ManifestSHA256:selected.ManifestSHA256,Policy:controllerStartupPolicy(login,previous),CommandSHA256:controllerCommandIdentity(java,arguments,directory)}
	if err := writeControllerJSON(root,"startup.json",receipt); err != nil { return errors.New("Controller Task Was Written But Its Ownership Receipt Requires Recovery") }
	return writeControllerJSON(root,"startup.pending.json",map[string]any{"schemaVersion":1,"state":"SETTLED","serviceId":selected.ServiceID,"target":name,"sha256":receipt.SHA256})
}

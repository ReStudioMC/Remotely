package main

import (
	"bufio"
	"encoding/base64"
	"encoding/binary"
	"encoding/json"
	"errors"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"time"
	"unicode/utf16"
	"unsafe"

	"golang.org/x/sys/windows"
)

type controllerWindowsTask struct {
	Exists       bool   `json:"exists"`
	State        int    `json:"state"`
	Verified     bool   `json:"verified"`
	History      bool   `json:"history"`
	InstanceGUID string `json:"instanceGuid"`
	EnginePID    int64  `json:"enginePid"`
	EngineStart  string `json:"engineStart"`
	ParentPID    int64  `json:"parentPid"`
}

type controllerWindowsRun struct {
	SchemaVersion  int    `json:"schemaVersion"`
	ManifestSHA256 string `json:"manifestSha256"`
	LaunchID       string `json:"launchId"`
	InstanceGUID   string `json:"instanceGuid"`
	PID            int64  `json:"pid"`
	Start          string `json:"start"`
	Epoch          string `json:"epoch"`
}

type controllerPowerShellSession struct {
	command *exec.Cmd
	input io.WriteCloser
	output *bufio.Reader
	closed bool
}

func openControllerPowerShellSession() (*controllerPowerShellSession, error) {
	defer controllerPhase("powershell.open")()
	directory, err := windows.GetSystemDirectory()
	if err != nil { return nil, err }
	executable := filepath.Join(directory, "WindowsPowerShell", "v1.0", "powershell.exe")
	if err := controllerSecurePath(executable, false); err != nil { return nil, err }
	environment, err := controllerWindowsEnvironment(executable, true)
	if err != nil { return nil, err }
	script := `$ProgressPreference='SilentlyContinue'
while($null -ne ($line=[Console]::In.ReadLine())) {
    try {
        $code=[Text.Encoding]::UTF8.GetString([Convert]::FromBase64String($line))
        $values=@(& ([ScriptBlock]::Create($code)))
        $reply=@{output=($values -join [Environment]::NewLine);error=$false}
    } catch {$reply=@{output='Controller Task Query Failed';error=$true}}
    [Console]::Out.WriteLine(($reply|ConvertTo-Json -Compress))
}`
	units := utf16.Encode([]rune(script))
	encoded := make([]byte, len(units)*2)
	for index, value := range units { binary.LittleEndian.PutUint16(encoded[index*2:], value) }
	command := exec.Command(executable, "-NoLogo", "-NoProfile", "-NonInteractive", "-EncodedCommand", base64.StdEncoding.EncodeToString(encoded))
	command.Env = environment
	command.Stderr = io.Discard
	input, err := command.StdinPipe()
	if err != nil { return nil, err }
	output, err := command.StdoutPipe()
	if err != nil { input.Close(); return nil, err }
	if err := command.Start(); err != nil { input.Close(); output.Close(); return nil, err }
	return &controllerPowerShellSession{command: command, input: input, output: bufio.NewReaderSize(output, 65537)}, nil
}

func (session *controllerPowerShellSession) query(script string) ([]byte, error) {
	defer controllerPhase("powershell.query")()
	if session.closed { return nil, errors.New("Controller Task Query Session Is Closed") }
	timer := time.AfterFunc(30*time.Second, func() { _ = session.command.Process.Kill() })
	defer timer.Stop()
	if _, err := io.WriteString(session.input, base64.StdEncoding.EncodeToString([]byte(script))+"\n"); err != nil {
		session.close()
		return nil, err
	}
	raw, err := session.output.ReadSlice('\n')
	if err != nil || len(raw) > 65536 {
		session.close()
		return nil, errors.New("Controller Task Query Response Is Incomplete Or Too Large")
	}
	var result struct {
		Output string `json:"output"`
		Error bool `json:"error"`
	}
	if err := json.Unmarshal(raw, &result); err != nil {
		session.close()
		return nil, err
	}
	if result.Error { return nil, errors.New("Controller Task Query Failed") }
	return []byte(result.Output), nil
}

func (session *controllerPowerShellSession) close() {
	if session.closed { return }
	session.closed = true
	_ = session.input.Close()
	_ = session.command.Process.Kill()
	_ = session.command.Wait()
}

func inspectControllerWindowsTask(root string, pid int64, creation string) (*controllerWindowsTask, error) {
	return inspectControllerWindowsTaskWith(root, pid, creation, controllerPowerShell)
}

func inspectControllerWindowsTaskWith(root string, pid int64, creation string, query func(string) ([]byte, error)) (*controllerWindowsTask, error) {
	defer controllerPhase("broker.task")()
	user, err := windows.GetCurrentProcessToken().GetTokenUser()
	if err != nil {
		return nil, err
	}
	name := controllerStartupName(root)
	selected, err := readControllerSelection(root)
	if err != nil || selected == nil {
		return nil, errors.New("Controller Task Selection Is Unconfirmed")
	}
	java := strings.ReplaceAll(selected.JavaPath, "'", "''")
	script := `$ErrorActionPreference='Stop'
if($null -eq $global:controllerScheduler) {
    $global:controllerScheduler=New-Object -ComObject 'Schedule.Service'
    $global:controllerScheduler.Connect()
}
$service=$global:controllerScheduler
$task=$null
try {$task=$service.GetFolder('\').GetTask('` + name + `')} catch {if($_.Exception.HResult -ne -2147024894 -and ($null -eq $_.Exception.InnerException -or $_.Exception.InnerException.HResult -ne -2147024894)) {throw}}
if($null -eq $task) {Write-Output '{"exists":false,"state":0,"verified":false}'; return}
$verified=$false
$history=$false
$instanceGuid=''
$enginePidValue=0
$engineStart=''
$parentPidValue=0
`
	var watch controllerProcessWatch
	if pid > 0 {
		if _, err := strconv.ParseUint(creation, 10, 64); err != nil {
			return nil, errors.New("Controller Kernel Creation Identity Is Invalid")
		}
		if !controllerActivationPattern.MatchString(selected.LaunchID) {
			return nil, errors.New("Controller Task Launch Identity Is Missing")
		}
		watch, err = observeControllerProcess(pid)
		if err != nil { return nil, err }
		defer watch.close()
		process := watch.identity()
		if process.Start != creation || process.LaunchID != selected.LaunchID || !strings.EqualFold(process.Executable, selected.JavaPath) {
			return nil, errors.New("Controller Task Kernel Identity Changed")
		}
		native := watch.(*controllerWindowsProcess)
		var basic windows.PROCESS_BASIC_INFORMATION
		if err := windows.NtQueryInformationProcess(native.handle, windows.ProcessBasicInformation, unsafe.Pointer(&basic), uint32(unsafe.Sizeof(basic)), nil); err != nil { return nil, err }
		var session uint32
		if err := windows.ProcessIdToSessionId(uint32(pid), &session); err != nil { return nil, err }
		script += `$pidValue=` + strconv.FormatInt(pid, 10) + `
$expectedStart=[DateTime]::FromFileTimeUtc(` + creation + `)
$parentPidNative=` + strconv.FormatUint(uint64(basic.InheritedFromUniqueProcessId), 10) + `
$sessionNative=` + strconv.FormatUint(uint64(session), 10) + `
$definition=$task.Definition
$principal=[string]$definition.Principal.UserId
if($principal.StartsWith('S-1-')) {$sid=$principal} else {$sid=(New-Object System.Security.Principal.NTAccount($principal)).Translate([System.Security.Principal.SecurityIdentifier]).Value}
if($sid -ne '` + user.User.Sid.String() + `' -or ([int]$definition.Principal.LogonType -ne 2 -and [int]$definition.Principal.LogonType -ne 3) -or $definition.Actions.Count -ne 1) {throw 'Controller Task Principal Or Action Changed'}
if([int]$definition.Principal.LogonType -eq 3 -and $sessionNative -le 0) {throw 'Controller Interactive Session Changed'}
$action=$definition.Actions.Item(1)
if([int]$action.Type -ne 0 -or -not [string]::Equals([IO.Path]::GetFullPath($action.Path),[IO.Path]::GetFullPath('` + java + `'),[StringComparison]::OrdinalIgnoreCase)) {throw 'Controller Task Action Image Changed'}
$noncePattern='(?:^| )-Drestudio\.controller\.launchId=` + selected.LaunchID + `(?: |$)'
if([regex]::Matches([string]$action.Arguments,$noncePattern).Count -ne 1) {throw 'Controller Task Launch Argument Changed'}
try {
    $instances=@($task.GetInstances(0))
    if($instances.Count -eq 1) {
        $running=$instances[0]
        $running.Refresh()
        $instanceGuid=([Guid]$running.InstanceGuid).ToString('D')
        $enginePidValue=[long]$running.EnginePID
        $parentPidValue=$parentPidNative
        if($instanceGuid -ne [Guid]::Empty.ToString('D') -and $running.Path -eq '\` + name + `' -and [int]$running.State -eq 4 -and $enginePidValue -gt 0 -and ($enginePidValue -eq $pidValue -or $parentPidValue -eq $enginePidValue)) {
            $engine=[Diagnostics.Process]::GetProcessById($enginePidValue)
            try {
                $created=$engine.StartTime.ToUniversalTime().ToFileTimeUtc()
                if(-not $engine.HasExited -and $created -le $expectedStart.ToFileTimeUtc()) {
                    $engineStart=$created.ToString()
                    $verified=$true
                }
            } finally {$engine.Dispose()}
        }
    }
} catch {$verified=$false}
if(-not $verified) {
    try {
        $log=Get-WinEvent -ListLog 'Microsoft-Windows-TaskScheduler/Operational'
        if($log.IsEnabled) {
            $provider=[System.Diagnostics.Eventing.Reader.ProviderMetadata]::new('Microsoft-Windows-TaskScheduler',[System.Diagnostics.Eventing.Reader.EventLogSession]::GlobalSession,[Globalization.CultureInfo]::GetCultureInfo('en-US'))
            try {
                if($provider.Id.ToString('D') -ne 'de7b24ea-73c8-4a09-985d-5bdadcfa9017') {throw 'Task Scheduler Provider Identity Changed'}
                $schema=@($provider.Events|Where-Object {$_.Id -eq 129 -and $_.Version -eq 0})
                if($schema.Count -ne 1 -or $schema[0].LogLink.LogName -ne 'Microsoft-Windows-TaskScheduler/Operational') {throw 'Task Scheduler Event Schema Changed'}
                $template=[xml]$schema[0].Template
                $fields=@($template.template.data)
                if($fields.Count -ne 3 -or $fields[0].name -cne 'TaskName' -or $fields[0].inType -cne 'win:UnicodeString' -or $fields[1].name -cne 'Path' -or $fields[1].inType -cne 'win:UnicodeString' -or $fields[2].name -cne 'ProcessID' -or $fields[2].inType -cne 'win:UInt32') {throw 'Task Scheduler Process Template Changed'}
                $description=[regex]::Replace(([string]$schema[0].Description).Trim(),'\s+',' ')
                $description=[regex]::Replace($description,'%([123])![sud]!','%$1')
                if($description -cne 'Task Scheduler launch task "%1", instance "%2" with process ID %3.') {throw 'Task Scheduler Process Event Semantics Changed'}
                $events=Get-WinEvent -FilterHashtable @{LogName='Microsoft-Windows-TaskScheduler/Operational';Id=129;StartTime=$expectedStart;EndTime=$expectedStart.AddSeconds(5)} -MaxEvents 256
                foreach($event in $events) {
                    $xml=[xml]$event.ToXml()
                    $data=@{}
                    $valid=$true
                    foreach($entry in $xml.Event.EventData.Data) {if($data.ContainsKey([string]$entry.Name)) {$valid=$false}; $data[[string]$entry.Name]=[string]$entry.'#text'}
                    if($valid -and $data.Count -eq 3 -and $event.ProviderName -eq 'Microsoft-Windows-TaskScheduler' -and $xml.Event.System.Channel -eq 'Microsoft-Windows-TaskScheduler/Operational' -and $data['TaskName'] -eq '\` + name + `' -and [long]$data['ProcessID'] -eq $pidValue -and $event.ProviderId.ToString('D') -eq 'de7b24ea-73c8-4a09-985d-5bdadcfa9017' -and $event.Version -eq 0 -and $event.TimeCreated.ToUniversalTime() -ge $expectedStart -and $event.TimeCreated.ToUniversalTime() -le $expectedStart.AddSeconds(5) -and [string]::Equals([IO.Path]::GetFullPath($data['Path']),[IO.Path]::GetFullPath('` + java + `'),[StringComparison]::OrdinalIgnoreCase)) {$verified=$true; $history=$true; break}
                }
            } finally {$provider.Dispose()}
        }
    } catch {$verified=$false}
}
`
	}
	script += `@{exists=$true;state=[int]$task.State;verified=$verified;history=$history;instanceGuid=$instanceGuid;enginePid=$enginePidValue;engineStart=$engineStart;parentPid=$parentPidValue}|ConvertTo-Json -Compress`
	raw, err := query(script)
	if err != nil {
		return nil, controllerUnavailable("WINDOWS_TASK_IDENTITY", "Task Scheduler S4U Access And Readable Same-Account Process Identity Are Required")
	}
	if watch != nil {
		if err := watch.current(); err != nil { return nil, err }
	}
	var result controllerWindowsTask
	if err := json.Unmarshal(raw, &result); err != nil {
		return nil, err
	}
	return &result, nil
}

func preflightControllerHostBroker(string) error { return nil }

func startControllerHostBroker(root string, selected *controllerSelection, java string, arguments []string, directory string) error {
	defer controllerPhase("broker.start")()
	previous, err := readControllerStartupReceipt(root)
	if err != nil {
		return err
	}
	session, err := openControllerPowerShellSession()
	if err != nil { return err }
	defer session.close()
	task, err := inspectControllerWindowsTaskWith(root, 0, "", session.query)
	if err != nil {
		return err
	}
	if task.Exists {
		if previous == nil || previous.Kind != "windows-user-task" {
			return errors.New("Existing User Task Is Not Owned By This Controller")
		}
		if task.State == 2 || task.State == 4 {
			return errors.New("Previous Controller Task Must Become Quiescent Before Launch")
		}
	}
	if err := registerControllerStartup(root, selected, java, arguments, directory, false); err != nil {
		detail := strings.TrimSpace(err.Error())
        if len(detail) > 160 { detail = detail[:160] }
        return controllerUnavailable("WINDOWS_USER_TASK", "Could Not Register Controller Task: " + detail)
	}
	script := `$ErrorActionPreference='Stop'; $service=$global:controllerScheduler; $task=$service.GetFolder('\').GetTask('` + controllerStartupName(root) + `'); $running=$task.Run($null); if($null -eq $running) {throw 'Controller Task Did Not Return Its Running Instance'}; @{instanceGuid=([Guid]$running.InstanceGuid).ToString('D')}|ConvertTo-Json -Compress`
	raw, err := session.query(script)
	if err != nil {
		return controllerBrokerFailure(err)
	}
	var started struct {
		InstanceGUID string `json:"instanceGuid"`
	}
	if err := json.Unmarshal(raw, &started); err != nil {
		return err
	}
	if !validControllerTaskGUID(started.InstanceGUID) {
		return errors.New("Controller Task Did Not Return A Valid Running Instance")
	}
	return writeControllerJSON(root, "broker-run.json", controllerWindowsRun{SchemaVersion: 1, ManifestSHA256: selected.ManifestSHA256, LaunchID: selected.LaunchID, InstanceGUID: started.InstanceGUID})
}

func verifyControllerHostBroker(root string, receipt *controllerStartupReceipt, discovery *controllerDiscovery) error {
	defer controllerPhase("broker.verify")()
	if receipt.Kind != "windows-user-task" || receipt.Target != "\\"+controllerStartupName(root) {
		return errors.New("Controller Task Identity Changed")
	}
	directory, err := windows.GetSystemDirectory()
	if err != nil {
		return err
	}
	raw, err := runControllerHostCommand(filepath.Join(directory, "schtasks.exe"), "/Query", "/TN", receipt.Target, "/XML")
	if err != nil || controllerBytesDigest(raw) != receipt.SHA256 {
		return errors.New("Controller User Task Definition Changed")
	}
	selected, err := readControllerSelection(root)
	if err != nil || selected == nil || len(selected.Storage) != 5 {
		return errors.New("Controller Selected Native Storage Identity Is Missing")
	}
	if err := verifyControllerStoragePaths(selected.Storage); err != nil {
		return err
	}
	watch, err := observeControllerProcess(discovery.PID)
	if err != nil {
		return err
	}
	defer watch.close()
	process := watch.identity()
	runtimeDir, err := controllerRuntimeDirectory(root)
	if err != nil {
		return err
	}
	image := ""
	for _, storage := range selected.Storage {
		if storage.Role == "java" && storage.Path == selected.JavaPath {
			image = storage.VolumeSerial + ":" + storage.FileID
		}
	}
	if process.ExecutableIdentity != image || !strings.EqualFold(process.Executable, selected.JavaPath) || process.RuntimePath != runtimeDir || process.LaunchID != selected.LaunchID || discovery.LaunchID != selected.LaunchID {
		return errors.New("Controller Task JVM Does Not Match The Selected Kernel Image And Runtime")
	}
	session, err := openControllerPowerShellSession()
	if err != nil { return err }
	defer session.close()
	task, err := inspectControllerWindowsTaskWith(root, discovery.PID, process.Start, session.query)
	if err != nil {
		return err
	}
	if !task.Exists || task.State != 4 || !task.Verified {
		return controllerUnavailable("WINDOWS_TASK_PROCESS", "The Controller Requires Its Exact Running Task Instance Or A Matching Primary Task Process Event")
	}
	if !task.History {
		if !validControllerTaskGUID(task.InstanceGUID) || task.EnginePID < 1 || task.EnginePID > 4294967295 || task.EngineStart == "" || task.EnginePID != process.PID && task.ParentPID != task.EnginePID {
			return errors.New("Controller Running Task Instance Is Incomplete")
		}
		actualStart, err := strconv.ParseUint(process.Start, 10, 64)
		if err != nil {
			return err
		}
		engineHandle := windows.Handle(0)
		if task.EnginePID != process.PID {
			engineHandle, err = windows.OpenProcess(windows.PROCESS_QUERY_LIMITED_INFORMATION|windows.SYNCHRONIZE, false, uint32(task.EnginePID))
			if err != nil {
				return controllerUnavailable("WINDOWS_TASK_ENGINE_IDENTITY", "The Actual Task Engine Requires Query And Synchronize Access Without Elevation")
			}
			defer windows.CloseHandle(engineHandle)
			var created, exited, kernel, user windows.Filetime
			if err := windows.GetProcessTimes(engineHandle, &created, &exited, &kernel, &user); err != nil {
				return err
			}
			actualStart = uint64(created.HighDateTime)<<32 | uint64(created.LowDateTime)
			state, err := windows.WaitForSingleObject(engineHandle, 0)
			if err != nil || state != uint32(windows.WAIT_TIMEOUT) {
				return errors.New("The Actual Task Engine Is Not Live")
			}
		}
		reportedStart, err := strconv.ParseUint(task.EngineStart, 10, 64)
		if err != nil {
			return err
		}
		childStart, err := strconv.ParseUint(process.Start, 10, 64)
		if err != nil {
			return err
		}
		difference := actualStart - reportedStart
		if reportedStart > actualStart {
			difference = reportedStart - actualStart
		}
		if difference > 10 || actualStart > childStart {
			return errors.New("Controller Task Engine Creation Changed")
		}
		repeated, err := inspectControllerWindowsTaskWith(root, discovery.PID, process.Start, session.query)
		if err != nil {
			return err
		}
		if !repeated.Exists || repeated.State != 4 || !repeated.Verified || repeated.InstanceGUID != task.InstanceGUID || repeated.EnginePID != task.EnginePID || repeated.EngineStart != task.EngineStart || repeated.ParentPID != task.ParentPID {
			return errors.New("Controller Running Task Instance Changed During Native Admission")
		}
		if engineHandle != 0 {
			state, err := windows.WaitForSingleObject(engineHandle, 0)
			if err != nil || state != uint32(windows.WAIT_TIMEOUT) {
				return errors.New("The Actual Task Engine Exited During Admission")
			}
		}
	}
	runPath := filepath.Join(root, "broker-run.json")
	if err := controllerSecretPath(runPath); err != nil {
		return err
	}
	raw, err = readControllerBytes(runPath, 8192)
	if err != nil {
		return err
	}
	var prior controllerWindowsRun
	if err := decodeControllerRecord(raw, &prior, []string{"schemaVersion", "manifestSha256", "launchId", "instanceGuid", "pid", "start", "epoch"}); err != nil {
		return err
	}
	if prior.PID < 0 || prior.PID > 4294967295 || prior.PID == 0 && (prior.Start != "" || prior.Epoch != "") || prior.PID > 0 && !controllerActivationPattern.MatchString(prior.Epoch) {
		return errors.New("Previous Controller Task Incarnation Is Invalid")
	}
	if prior.PID > 0 {
		if _, err := strconv.ParseUint(prior.Start, 10, 64); err != nil {
			return errors.New("Previous Controller Kernel Creation Identity Is Invalid")
		}
	}
	if prior.SchemaVersion != 1 || prior.ManifestSHA256 != selected.ManifestSHA256 || prior.LaunchID != selected.LaunchID || !validControllerTaskGUID(prior.InstanceGUID) {
		return errors.New("Controller Returned Task Instance Changed Before Initial Admission")
	}
    if !task.History && prior.PID == 0 && prior.InstanceGUID != task.InstanceGUID {
        active, _, err := readControllerRetirement(runtimeDir)
        if err != nil { return err }
        if active == nil || active.State != "ACTIVE" || active.ServiceID != selected.ServiceID || active.Epoch != discovery.Epoch || active.BuildID != selected.BuildID || active.ReleaseID != selected.ReleaseID || active.ManifestSHA256 != selected.ManifestSHA256 || active.OperationID != "" {
            return errors.New("Restarted Controller Task Has No Matching Active Owner Receipt")
        }
        info, err := inspectControllerOwner(discovery)
        if err != nil { return err }
        if info.ServiceID != selected.ServiceID || info.Epoch != discovery.Epoch || info.Build != selected.BuildID { return errors.New("Restarted Controller Owner Changed During Admission") }
        if err := watch.current(); err != nil { return err }
        history := filepath.Join(root, "broker-history")
        if err := controllerPrivateDirectory(history); err != nil { return err }
        retained := filepath.Join(history, controllerBytesDigest(raw)+".json")
        if original, err := readControllerBytes(retained, 8192); err == nil {
            if controllerBytesDigest(original) != controllerBytesDigest(raw) { return errors.New("Original Controller Task Evidence Changed") }
        } else if !errors.Is(err, os.ErrNotExist) { return err
        } else if err := writeControllerFile(retained, raw, 0600); err != nil { return err }
        if err := syncControllerDirectory(history); err != nil { return err }
    }
	instance := task.InstanceGUID
	if !validControllerTaskGUID(instance) {
		instance = prior.InstanceGUID
	}
	if err := writeControllerJSON(root, "broker-run.json", controllerWindowsRun{SchemaVersion: 1, ManifestSHA256: selected.ManifestSHA256, LaunchID: selected.LaunchID, InstanceGUID: instance, PID: process.PID, Start: process.Start, Epoch: discovery.Epoch}); err != nil {
		return err
	}
	if err := watch.current(); err != nil {
		return err
	}
	return nil
}

func validControllerTaskGUID(value string) bool {
	guid, err := windows.GUIDFromString("{" + value + "}")
	return err == nil && guid != (windows.GUID{}) && strings.ToLower(strings.Trim(guid.String(), "{}")) == value
}

func controllerHostEnvironment(executable string) ([]string, error) {
	return controllerWindowsEnvironment(executable, true)
}

func controllerWindowsEnvironment(executable string, enrolled bool) ([]string, error) {
	defer controllerPhase("windows.environment")()
	token := windows.GetCurrentProcessToken()
	home, err := token.GetUserProfileDirectory()
	if err != nil {
		return nil, err
	}
	system, err := windows.GetSystemDirectory()
	if err != nil {
		return nil, err
	}
	root, err := windows.GetWindowsDirectory()
	if err != nil {
		return nil, err
	}
	local, err := token.KnownFolderPath(windows.FOLDERID_LocalAppData, windows.KF_FLAG_DEFAULT)
	if err != nil {
		return nil, err
	}
	roaming, err := token.KnownFolderPath(windows.FOLDERID_RoamingAppData, windows.KF_FLAG_DEFAULT)
	if err != nil {
		return nil, err
	}
	account, err := controllerAccount()
	if err != nil {
		return nil, err
	}
	if enrolled {
		if err := controllerWindowsReady(account); err != nil {
			return nil, err
		}
	} else if _, err := controllerWindowsStage(account); err != nil {
		return nil, err
	}
	temporary := filepath.Join(account.AnchorDirectory, "temporary")
	if err := controllerWindowsMakePath(temporary, nil); err != nil {
		return nil, err
	}
	proof, err := controllerWindowsObject(temporary, true, false)
	if err != nil {
		return nil, err
	}
	err = controllerWindowsPrivateHandle(proof.handle(), account.ID, true)
	proof.close()
	if err != nil {
		return nil, err
	}
	powershell := filepath.Join(system, "WindowsPowerShell", "v1.0")
	programData := filepath.Dir(account.AnchorDirectory)
	return []string{
		"SystemRoot=" + root, "SystemDrive=" + filepath.VolumeName(root), "WINDIR=" + root, "USERPROFILE=" + home,
		"ProgramData=" + programData, "ALLUSERSPROFILE=" + programData,
		"APPDATA=" + roaming, "LOCALAPPDATA=" + local, "TEMP=" + temporary, "TMP=" + temporary,
		"ComSpec=" + filepath.Join(system, "cmd.exe"),
		"PATH=" + system + ";" + powershell + ";" + filepath.Join(system, "wbem"),
		"PSModulePath=" + filepath.Join(powershell, "Modules"),
	}, nil
}

func controllerUnstartedBroker(root string, selected *controllerSelection) (bool, error) {
    receipt, err := readControllerStartupReceipt(root)
    if err != nil { return false, err }
    if receipt == nil || receipt.Kind != "windows-user-task" || receipt.Policy != "ON_DEMAND" || receipt.ServiceID != "" || receipt.ManifestSHA256 != selected.ManifestSHA256 || receipt.Target != "\\"+controllerStartupName(root) { return false, nil }
    task, err := inspectControllerWindowsTask(root, 0, "")
    if err != nil { return false, err }
    if !task.Exists || task.State == 2 || task.State == 4 { return false, nil }
    directory, err := windows.GetSystemDirectory()
    if err != nil { return false, err }
    raw, err := runControllerHostCommand(filepath.Join(directory, "schtasks.exe"), "/Query", "/TN", receipt.Target, "/XML")
    if err != nil { return false, err }
    if controllerBytesDigest(raw) != receipt.SHA256 { return false, errors.New("Unstarted Controller Task Definition Changed") }
    return true, nil
}

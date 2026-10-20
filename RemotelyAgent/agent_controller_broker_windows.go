package main

import (
	"encoding/json"
	"errors"
    "os"
	"path/filepath"
	"strconv"
	"strings"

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

func inspectControllerWindowsTask(root string, pid int64, creation string) (*controllerWindowsTask, error) {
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
$service=New-Object -ComObject 'Schedule.Service'
$service.Connect()
$task=$null
foreach($item in $service.GetFolder('\').GetTasks(0)) {if($item.Name -eq '` + name + `') {$task=$item; break}}
if($null -eq $task) {Write-Output '{"exists":false,"state":0,"verified":false}'; exit 0}
$verified=$false
$history=$false
$instanceGuid=''
$enginePidValue=0
$engineStart=''
$parentPidValue=0
`
	if pid > 0 {
		if _, err := strconv.ParseUint(creation, 10, 64); err != nil {
			return nil, errors.New("Controller Kernel Creation Identity Is Invalid")
		}
		if !controllerActivationPattern.MatchString(selected.LaunchID) {
			return nil, errors.New("Controller Task Launch Identity Is Missing")
		}
		script += `$pidValue=` + strconv.FormatInt(pid, 10) + `
$expectedStart=[DateTime]::FromFileTimeUtc(` + creation + `)
$process=Get-CimInstance Win32_Process -Filter ('ProcessId = '+$pidValue)
if($null -eq $process -or [Math]::Abs($process.CreationDate.ToFileTimeUtc()-$expectedStart.ToFileTimeUtc()) -gt 10) {throw 'Controller Kernel Process Creation Changed'}
$owner=Invoke-CimMethod -InputObject $process -MethodName GetOwnerSid
if($owner.ReturnValue -ne 0 -or $owner.Sid -ne '` + user.User.Sid.String() + `') {throw 'Controller Process User Changed'}
$principal=[string]$task.Definition.Principal.UserId
if($principal.StartsWith('S-1-')) {$sid=$principal} else {$sid=(New-Object System.Security.Principal.NTAccount($principal)).Translate([System.Security.Principal.SecurityIdentifier]).Value}
if($sid -ne '` + user.User.Sid.String() + `' -or ([int]$task.Definition.Principal.LogonType -ne 2 -and [int]$task.Definition.Principal.LogonType -ne 3) -or $task.Definition.Actions.Count -ne 1) {throw 'Controller Task Principal Or Action Changed'}
if([int]$task.Definition.Principal.LogonType -eq 3 -and [int]$process.SessionId -le 0) {throw 'Controller Interactive Session Changed'}
$action=$task.Definition.Actions.Item(1)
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
        $parentPidValue=[long]$process.ParentProcessId
        if($instanceGuid -ne [Guid]::Empty.ToString('D') -and $running.Path -eq '\` + name + `' -and [int]$running.State -eq 4 -and $enginePidValue -gt 0 -and ($enginePidValue -eq $pidValue -or $parentPidValue -eq $enginePidValue)) {
            $engine=Get-CimInstance Win32_Process -Filter ('ProcessId = '+$enginePidValue)
            if($null -ne $engine -and $engine.CreationDate.ToFileTimeUtc() -le $expectedStart.ToFileTimeUtc()) {
                $engineStart=$engine.CreationDate.ToFileTimeUtc().ToString()
                $verified=$true
            }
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
	raw, err := controllerPowerShell(script)
	if err != nil {
		return nil, controllerUnavailable("WINDOWS_TASK_IDENTITY", "Task Scheduler S4U Access And Readable Same-Account Process Identity Are Required")
	}
	var result controllerWindowsTask
	if err := json.Unmarshal(raw, &result); err != nil {
		return nil, err
	}
	return &result, nil
}

func startControllerHostBroker(root string, selected *controllerSelection, java string, arguments []string, directory string) error {
	previous, err := readControllerStartupReceipt(root)
	if err != nil {
		return err
	}
	task, err := inspectControllerWindowsTask(root, 0, "")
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
	script := `$ErrorActionPreference='Stop'; $service=New-Object -ComObject 'Schedule.Service'; $service.Connect(); $task=$service.GetFolder('\').GetTask('` + controllerStartupName(root) + `'); $running=$task.Run($null); if($null -eq $running) {throw 'Controller Task Did Not Return Its Running Instance'}; @{instanceGuid=([Guid]$running.InstanceGuid).ToString('D')}|ConvertTo-Json -Compress`
	raw, err := controllerPowerShell(script)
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
	task, err := inspectControllerWindowsTask(root, discovery.PID, process.Start)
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
		repeated, err := inspectControllerWindowsTask(root, discovery.PID, process.Start)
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
	return []string{"SystemRoot=" + root, "WINDIR=" + root, "USERPROFILE=" + home, "APPDATA=" + roaming, "LOCALAPPDATA=" + local, "TEMP=" + temporary, "TMP=" + temporary, "ComSpec=" + filepath.Join(system, "cmd.exe"), "PATH=" + system + ";" + powershell + ";" + filepath.Join(system, "wbem"), "PSModulePath=" + filepath.Join(powershell, "Modules")}, nil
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

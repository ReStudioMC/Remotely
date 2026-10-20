package main

import (
    "context"
    "errors"
    "os"
    "os/exec"
    "strconv"
    "strings"
    "time"
)

func controllerAccountHome() (string,error) {
    uid := strconv.Itoa(os.Geteuid())
    if err := controllerSecurePath("/usr/bin/getent",false); err == nil {
        ctx, cancel := context.WithTimeout(context.Background(),10*time.Second)
        defer cancel()
        command := exec.CommandContext(ctx,"/usr/bin/getent","passwd",uid)
        command.Env = []string{"LANG=C","LC_ALL=C","PATH=/usr/bin:/bin"}
        var output controllerOutput
        command.Stdout = &output
        command.Stderr = &output
        if err := command.Run(); err != nil { return "",controllerUnavailable("ACCOUNT_DIRECTORY","The OS Account Directory Could Not Be Read") }
        return controllerPasswdHome(output.String(),uid)
    }
    if err := controllerSecurePath("/etc/passwd",false); err != nil { return "",err }
    raw, err := readControllerBytes("/etc/passwd",4194304)
    if err != nil { return "",err }
    return controllerPasswdHome(string(raw),uid)
}

func controllerPasswdHome(raw,uid string) (string,error) {
    found := ""
    for _, line := range strings.Split(strings.TrimSuffix(raw,"\n"),"\n") {
        if line == "" || strings.HasPrefix(line,"#") { continue }
        fields := strings.Split(line,":")
        if len(fields) != 7 { return "",errors.New("Controller Account Directory Is Ambiguous") }
        if fields[2] != uid { continue }
        if found != "" || fields[0] == "" || strings.ContainsAny(fields[5],"\x00\r\n") { return "",errors.New("Controller Account Directory Is Ambiguous") }
        found = fields[5]
    }
    if found == "" { return "",controllerUnavailable("ACCOUNT_DIRECTORY","The Actual Account Home Must Be Available From The OS Account Directory") }
    return found,nil
}

package main

import (
    "errors"
    "os"
    "os/user"
    "strconv"
    "strings"
)

func controllerAccountHome() (string,error) {
    uid := strconv.Itoa(os.Geteuid())
    account, err := user.LookupId(uid)
    if err != nil { return "",controllerUnavailable("ACCOUNT_DIRECTORY","The Actual Account Home Must Be Available From The OS Directory Service") }
    if account.Uid != uid || account.HomeDir == "" || strings.ContainsAny(account.HomeDir,"\x00\r\n") { return "",errors.New("Controller Account Directory Is Ambiguous") }
    return account.HomeDir,nil
}

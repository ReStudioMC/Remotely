package main

import (
	"bytes"
	"crypto/subtle"
	"errors"
	"net"
	"net/url"
	"os"
	"regexp"
	"strings"
	"syscall/js"
	"time"

	"github.com/pkg/sftp"
	"golang.org/x/crypto/ssh"
)

const (
	setupMaxOutput = 64 * 1024
	setupMaxFile   = 256 * 1024 * 1024
)

var setupPath = regexp.MustCompile(`^/ws/remotely-web/ssh-setup/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$`)
var setupTicket = regexp.MustCompile(`^[A-Za-z0-9_-]{32,256}$`)

type setupRequest struct {
	endpoint   string
	ticket     string
	username   string
	password   []byte
	key        []byte
	passphrase []byte
}

type setupStep struct {
	id      int
	kind    string
	command string
	path    string
	timeout time.Duration
	size    int
	data    []byte
}

type setupUpload struct {
	id        int
	client    *sftp.Client
	file      *sftp.File
	path      string
	remaining int
}

type setupOutput struct {
	content bytes.Buffer
}

func (output *setupOutput) Write(data []byte) (int, error) {
	if len(data) > setupMaxOutput-output.content.Len() {
		return 0, errors.New("setup output exceeds limit")
	}
	return output.content.Write(data)
}

func stringValue(value js.Value) string {
	if value.Type() != js.TypeString {
		return ""
	}
	return value.String()
}

func copySecret(value js.Value, limit int) ([]byte, bool) {
	if value.Type() != js.TypeObject || !value.InstanceOf(js.Global().Get("Uint8Array")) {
		return nil, false
	}
	defer value.Call("fill", 0)
	size := value.Get("byteLength").Int()
	if size < 1 || size > limit {
		return nil, false
	}
	secret := make([]byte, size)
	js.CopyBytesToGo(secret, value)
	return secret, true
}

func (request *setupRequest) clearCredentials() {
	clear(request.password)
	clear(request.key)
	clear(request.passphrase)
	request.password = nil
	request.key = nil
	request.passphrase = nil
}

func (request setupRequest) valid() bool {
	endpoint, err := url.Parse(request.endpoint)
	return err == nil && endpoint.Scheme == "wss" && endpoint.Host != "" && endpoint.User == nil &&
		endpoint.RawQuery == "" && endpoint.Fragment == "" && setupPath.MatchString(endpoint.EscapedPath()) &&
		setupTicket.MatchString(request.ticket) && request.username != "" && len(request.username) <= 512 &&
		((len(request.password) > 0 && len(request.key) == 0 && len(request.passphrase) == 0) ||
			(len(request.password) == 0 && len(request.key) > 0))
}

func (request setupRequest) auth() (ssh.AuthMethod, error) {
	if len(request.key) == 0 {
		return ssh.Password(string(request.password)), nil
	}
	var signer ssh.Signer
	var err error
	if len(request.passphrase) == 0 {
		signer, err = ssh.ParsePrivateKey(request.key)
	} else {
		signer, err = ssh.ParsePrivateKeyWithPassphrase(request.key, request.passphrase)
	}
	if err != nil {
		return nil, err
	}
	return ssh.PublicKeys(signer), nil
}

func (current *operation) runSetup(request setupRequest) {
	defer request.clearCredentials()
	if !request.valid() {
		current.fail("configuration_invalid", "SSH Setup Configuration Is Invalid")
		return
	}
	auth, err := request.auth()
	request.clearCredentials()
	if err != nil {
		current.fail("private_key_invalid", "The SSH Key Or Passphrase Is Invalid")
		return
	}
	carrier, err := openCarrier(current, request.endpoint, request.ticket, true)
	request.ticket = ""
	if err != nil {
		current.fail(classifyCarrier(err), carrierMessage(err))
		return
	}
	carrier.SetDeadline(time.Now().Add(60 * time.Second))
	config := &ssh.ClientConfig{
		User: request.username,
		Auth: []ssh.AuthMethod{auth},
		HostKeyCallback: func(_ string, _ net.Addr, key ssh.PublicKey) error {
			expected := ssh.FingerprintSHA256(key)
			emit("setup-fingerprint", "", expected)
			select {
			case actual := <-current.fingerprint:
				if subtle.ConstantTimeCompare([]byte(actual), []byte(expected)) == 1 {
					carrier.SetDeadline(time.Now().Add(15 * time.Second))
					return nil
				}
				return errHostKeyMismatch
			case <-time.After(45 * time.Second):
				return deadlineError{}
			case <-current.closed:
				return errCarrierClosed
			case <-carrier.closed:
				return errCarrierClosed
			}
		},
	}
	connection, channels, requests, err := ssh.NewClientConn(carrier, "controller-setup", config)
	config.Auth = nil
	auth = nil
	if err != nil {
		switch {
		case errors.Is(err, errHostKeyMismatch):
			current.fail("host_key_mismatch", "SSH Host Fingerprint Was Not Confirmed")
		case errors.As(err, new(deadlineError)):
			current.fail("host_key_timeout", "SSH Host Fingerprint Confirmation Expired")
		default:
			current.fail("authentication_rejected", "SSH Authentication Was Rejected")
		}
		return
	}
	carrier.SetDeadline(time.Time{})
	client := ssh.NewClient(connection, channels, requests)
	if !current.bindClient(client) {
		client.Close()
		return
	}
	emit("setup-ready", "", "")
	go current.pumpKeepalive(client)
	go current.serveSetup(client)
	client.Wait()
	if !current.close(false) {
		emit("error", "connection_lost", "SSH Setup Connection Was Lost")
	}
}

func (current *operation) submitSetupStep(message js.Value) {
	id := message.Get("id")
	if id.Type() != js.TypeNumber || id.Int() <= 0 || current.isClosed() {
		return
	}
	step := setupStep{id: id.Int(), kind: stringValue(message.Get("kind"))}
	switch step.kind {
	case "exec":
		step.command = stringValue(message.Get("command"))
		step.data, _ = copySecret(message.Get("input"), 4096)
		timeout := message.Get("timeout")
		if timeout.Type() != js.TypeNumber || timeout.Int() < 1 || timeout.Int() > 245000 ||
			step.command == "" || len(step.command) > 64*1024 || strings.ContainsRune(step.command, 0) {
			clear(step.data)
			go current.fail("setup_command_invalid", "SSH Setup Command Is Invalid")
			return
		}
		step.timeout = time.Duration(timeout.Int()) * time.Millisecond
	case "upload":
		step.path = stringValue(message.Get("path"))
		size := message.Get("size")
		if size.Type() != js.TypeNumber || size.Int() < 1 || size.Int() > setupMaxFile ||
			step.path == "" || len(step.path) > 4096 || strings.ContainsRune(step.path, 0) {
			go current.fail("setup_transfer_invalid", "SSH Setup Upload Is Invalid")
			return
		}
		step.size = size.Int()
	case "chunk":
		data, valid := copySecret(message.Get("data"), maxFrameBytes)
		if !valid {
			go current.fail("setup_transfer_invalid", "SSH Setup Upload Is Invalid")
			return
		}
		step.data = data
	case "finish":
	default:
		return
	}
	select {
	case current.setupSteps <- step:
	default:
		clear(step.data)
		go current.fail("setup_step_pending", "An SSH Setup Step Is Already Running")
	}
}

func (current *operation) serveSetup(client *ssh.Client) {
	var upload *setupUpload
	defer func() {
		if upload != nil {
			upload.abort()
		}
	}()
	for {
		select {
		case <-current.closed:
			return
		case step := <-current.setupSteps:
			if upload != nil && (step.id != upload.id || step.kind != "chunk" && step.kind != "finish") {
				clear(step.data)
				current.fail("setup_step_changed", "SSH Setup Transfer Changed")
				return
			}
			switch step.kind {
			case "exec":
				current.runSetupExec(client, step)
			case "upload":
				upload = current.beginUpload(client, step)
			case "chunk":
				if upload == nil || len(step.data) > upload.remaining {
					clear(step.data)
					current.fail("setup_transfer_invalid", "SSH Setup Upload Is Invalid")
					return
				}
				err := writeAll(upload.file, step.data)
				upload.remaining -= len(step.data)
				clear(step.data)
				if err != nil {
					current.fail("setup_transfer_failed", "SSH Setup Upload Failed")
					return
				}
				emitSetupStep(step.id, "setup-upload-next", 0, "", "")
			case "finish":
				if upload == nil || upload.remaining != 0 {
					current.fail("setup_transfer_incomplete", "SSH Setup Upload Is Incomplete")
					return
				}
				if err := upload.file.Close(); err != nil {
					current.fail("setup_transfer_failed", "SSH Setup Upload Could Not Be Closed")
					return
				}
				upload.client.Close()
				upload = nil
				emitSetupStep(step.id, "setup-upload-done", 0, "", "")
			}
		}
	}
}

func (current *operation) runSetupExec(client *ssh.Client, step setupStep) {
	defer clear(step.data)
	timeout := time.AfterFunc(step.timeout, func() { current.fail("setup_command_timeout", "SSH Setup Command Expired") })
	defer timeout.Stop()
	session, err := client.NewSession()
	if err != nil {
		current.fail("setup_command_unavailable", "SSH Setup Command Could Not Start")
		return
	}
	defer session.Close()
	var stdout, stderr setupOutput
	if len(step.data) > 0 {
		session.Stdin = bytes.NewReader(step.data)
	}
	session.Stdout = &stdout
	session.Stderr = &stderr
	exit := 0
	if err := session.Run(step.command); err != nil {
		var result *ssh.ExitError
		if !errors.As(err, &result) {
			current.fail("setup_command_failed", "SSH Setup Command Did Not Complete")
			return
		}
		exit = result.ExitStatus()
	}
	emitSetupStep(step.id, "setup-exec-done", exit, stdout.content.String(), stderr.content.String())
}

func (current *operation) beginUpload(client *ssh.Client, step setupStep) *setupUpload {
	transfer, err := sftp.NewClient(client, sftp.MaxPacket(maxFrameBytes), sftp.UseConcurrentWrites(false))
	if err != nil {
		current.fail("setup_transfer_unavailable", "SSH Setup Upload Could Not Start")
		return nil
	}
	file, err := transfer.OpenFile(step.path, os.O_WRONLY|os.O_CREATE|os.O_EXCL)
	if err != nil {
		transfer.Close()
		current.fail("setup_transfer_rejected", "SSH Setup File Could Not Be Created")
		return nil
	}
	upload := &setupUpload{id: step.id, client: transfer, file: file, path: step.path, remaining: step.size}
	if err := file.Chmod(0600); err != nil {
		upload.abort()
		current.fail("setup_transfer_rejected", "SSH Setup File Could Not Be Secured")
		return nil
	}
	emitSetupStep(step.id, "setup-upload-next", 0, "", "")
	return upload
}

func (upload *setupUpload) abort() {
	upload.file.Close()
	upload.client.Remove(upload.path)
	upload.client.Close()
}

func emitSetupStep(id int, kind string, exit int, stdout string, stderr string) {
	message := js.Global().Get("Object").New()
	message.Set("type", kind)
	message.Set("id", id)
	message.Set("exit", exit)
	message.Set("stdout", stdout)
	message.Set("stderr", stderr)
	js.Global().Call("postMessage", message)
}

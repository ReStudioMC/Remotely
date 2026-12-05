//go:build linux || darwin || windows

package main

import (
	"bytes"
	"encoding/json"
	"errors"
	"io"
	"path/filepath"
	"strings"
)

type controllerAccountIdentity struct {
	ID               string
	Home             string
	LocatorDirectory string
	NewGate          bool
	AnchorDirectory  string
}

type controllerAccountLayout struct {
	SchemaVersion int    `json:"schemaVersion"`
	AccountID     string `json:"accountId"`
	LayoutID      string `json:"layoutId"`
	RuntimePath   string `json:"runtimePath"`
	UserDataPath  string `json:"userDataPath"`
	InstallPath   string `json:"installPath"`
}

func readControllerAccountLayout(root string) (*controllerAccountLayout, error) {
	if layout, admitted, err := controllerAccountResidentLayout(root); err != nil || admitted {
		return layout, err
	}
	path := filepath.Join(filepath.Dir(root), "layout.json")
	if err := controllerSecretPath(path); err != nil {
		return nil, err
	}
	raw, err := readControllerBytes(path, 65536)
	if err != nil {
		return nil, err
	}
	if err := controllerAccountVerifyLayout(root, raw); err != nil {
		return nil, err
	}
	return parseControllerAccountLayout(root, raw)
}

func parseControllerAccountLayout(root string, raw []byte) (*controllerAccountLayout, error) {
	var layout controllerAccountLayout
	if err := decodeControllerRecord(raw, &layout, []string{"schemaVersion", "accountId", "layoutId", "runtimePath", "userDataPath", "installPath"}); err != nil {
		return nil, err
	}
	if layout.SchemaVersion != 1 || !controllerActivationPattern.MatchString(layout.LayoutID) {
		return nil, errors.New("Controller Account Layout Identity Changed. Preserve Owner Recovery")
	}
	if layout.AccountID != controllerCurrentAccountID() {
		return nil, controllerUnavailable("CONTROLLER_LAYOUT_ACCOUNT", "The Saved Controller Layout Belongs To A Different OS Account. Connect With Its Original Account")
	}
	if layout.InstallPath != root {
		return nil, controllerUnavailable("CONTROLLER_LAYOUT_INSTALL", "The Saved Controller Installation Folder Differs From This Account's Controller Folder. Restore The Original Layout And Folder Together")
	}
	for _, path := range []string{layout.RuntimePath, layout.UserDataPath, layout.InstallPath} {
		if !filepath.IsAbs(path) || filepath.Clean(path) != path || strings.ContainsAny(path, "\x00\r\n") {
			return nil, errors.New("Controller Account Layout Path Is Invalid")
		}
		if err := controllerSecurePath(path, true); err != nil {
			return nil, err
		}
	}
	if layout.RuntimePath == layout.InstallPath || layout.UserDataPath == layout.InstallPath || layout.RuntimePath == layout.UserDataPath {
		return nil, errors.New("Controller Account Layout Roles Conflict")
	}
	return &layout, nil
}

func decodeControllerRecord(raw []byte, target any, fields []string) error {
	return decodeControllerNullableRecord(raw, target, fields, nil)
}

func decodeControllerNullableRecord(raw []byte, target any, fields, nullable []string) error {
	reader := json.NewDecoder(bytes.NewReader(raw))
	token, err := reader.Token()
	if err != nil || token != json.Delim('{') {
		return errors.New("Controller Account Record Is Not An Object")
	}
	values := make(map[string]json.RawMessage)
	for reader.More() {
		token, err := reader.Token()
		if err != nil {
			return err
		}
		name, valid := token.(string)
		if !valid {
			return errors.New("Controller Account Field Is Invalid")
		}
		if _, exists := values[name]; exists {
			return errors.New("Controller Account Record Has Duplicate Fields")
		}
		var value json.RawMessage
		if err := reader.Decode(&value); err != nil {
			return err
		}
		values[name] = value
	}
	if token, err := reader.Token(); err != nil || token != json.Delim('}') {
		return errors.New("Controller Account Record Is Incomplete")
	}
	if err := reader.Decode(new(any)); err != io.EOF {
		return errors.New("Controller Account Record Has Trailing Data")
	}
	if len(values) != len(fields) {
		return errors.New("Controller Account Record Fields Changed")
	}
	allowedNull := make(map[string]bool, len(nullable))
	for _, field := range nullable {
		allowedNull[field] = true
	}
	for _, field := range fields {
		if value, exists := values[field]; !exists || string(value) == "null" && !allowedNull[field] {
			return errors.New("Controller Account Field Is Missing")
		}
	}
	body, err := json.Marshal(values)
	if err != nil {
		return err
	}
	decoder := json.NewDecoder(bytes.NewReader(body))
	decoder.DisallowUnknownFields()
	return decoder.Decode(target)
}

func controllerRuntimeDirectory(root string) (string, error) {
	layout, err := readControllerAccountLayout(root)
	if err != nil {
		return "", err
	}
	return layout.RuntimePath, nil
}

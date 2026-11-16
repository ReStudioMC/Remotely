//go:build linux || darwin

package main

import (
	"strings"
	"testing"
)

func TestControllerSystemdStartupKeepsLiteralPathsAndCommandArguments(t *testing.T) {
	path := `/home/a $user%/with space/"quote"/back\slash`
	unit := string(controllerSystemdStartup("/usr/bin/java", []string{path}, path, path+"/controller.log", path+"/lib"))
	for _, line := range []string{
		`ExecStart="/usr/bin/java" "/home/a $$user%%/with space/\"quote\"/back\\slash"`,
		`WorkingDirectory=/home/a $user%%/with space/"quote"/back\slash`,
		`StandardOutput=append:/home/a $user%%/with space/"quote"/back\slash/controller.log`,
		`StandardError=append:/home/a $user%%/with space/"quote"/back\slash/controller.log`,
		`Environment="LD_LIBRARY_PATH=/home/a $user%%/with space/\"quote\"/back\\slash/lib"`,
	} {
		if !strings.Contains(unit, "\n"+line+"\n") {
			t.Fatalf("missing literal directive %q in %s", line, unit)
		}
	}
}

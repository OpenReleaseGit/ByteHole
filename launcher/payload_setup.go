//go:build setup

package main

import _ "embed"

// ByteHole-Setup.exe is this same program carrying everything it installs: ByteHole.exe, the app and its Java runtime.
//
//go:embed payload.zip
var payload []byte

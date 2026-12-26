package main

import (
	"fmt"
	"runtime"
	"syscall"
	"unsafe"

	"golang.org/x/sys/windows"
)

// Writing shortcuts, which the Windows shell only offers through COM.

var (
	coCreateInstance = windows.NewLazySystemDLL("ole32.dll").NewProc("CoCreateInstance")

	classShellLink   = windows.GUID{Data1: 0x00021401, Data4: [8]byte{0xC0, 7: 0x46}}
	interShellLink   = windows.GUID{Data1: 0x000214F9, Data4: [8]byte{0xC0, 7: 0x46}}
	interPersistFile = windows.GUID{Data1: 0x0000010B, Data4: [8]byte{0xC0, 7: 0x46}}
)

// object is a COM object: a pointer to its table of methods.
type object struct{ methods *[32]uintptr }

func create(class, inter *windows.GUID) (*object, error) {
	var made *object
	result, _, _ := coCreateInstance.Call(uintptr(unsafe.Pointer(class)), 0, 1, uintptr(unsafe.Pointer(inter)), uintptr(unsafe.Pointer(&made)))
	return made, failed(result)
}

// call runs a method by its place in the table.
func (o *object) call(method int, args ...uintptr) error {
	result, _, _ := syscall.SyscallN(o.methods[method], append([]uintptr{uintptr(unsafe.Pointer(o))}, args...)...)
	return failed(result)
}

func (o *object) release() { o.call(2) }

func failed(result uintptr) error {
	if int32(result) < 0 {
		return fmt.Errorf("Windows error %#x", uint32(result))
	}
	return nil
}

// makeShortcut writes a .lnk file that opens a program.
func makeShortcut(path, target, folder, description string) error {
	runtime.LockOSThread()
	defer runtime.UnlockOSThread()
	if windows.CoInitializeEx(0, windows.COINIT_APARTMENTTHREADED) == nil {
		defer windows.CoUninitialize()
	}
	link, err := create(&classShellLink, &interShellLink)
	if err != nil {
		return err
	}
	defer link.release()
	for _, set := range []struct {
		method int
		text   string
	}{{20, target}, {9, folder}, {7, description}} { // SetPath, SetWorkingDirectory, SetDescription
		if err := link.call(set.method, uintptr(utf16(set.text))); err != nil {
			return err
		}
	}
	var file *object
	if err := link.call(0, uintptr(unsafe.Pointer(&interPersistFile)), uintptr(unsafe.Pointer(&file))); err != nil {
		return err
	}
	defer file.release()
	return file.call(6, uintptr(utf16(path)), 1) // Save
}

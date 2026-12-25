package control

import (
	"reflect"
	"regexp"
	"testing"
)

func TestEscapeExtraAndInputExtras(t *testing.T) {
	if got, want := EscapeExtra(`a:b\c`), `a\:b\\c`; got != want {
		t.Fatalf("EscapeExtra = %q, want %q", got, want)
	}
	want := []string{`input:s:echo a\:b\\c`, "enter:b:true"}
	if got := InputExtras(`echo a:b\c`, true); !reflect.DeepEqual(got, want) {
		t.Fatalf("InputExtras = %v, want %v", got, want)
	}
}

func TestOwnLineSkipsTranscriptAndLog(t *testing.T) {
	dump := "state=Running phase=Running(host=phone) link=Up host=phone\n" +
		"guest reboots=2\n" +
		"shell host=local held=false columns=1 unseen=0 focus=launcher\n" +
		"|log| shell host=local focus=1\n" +
		"|1| shell host=local focus=1\n"
	if got := OwnLine(dump, regexp.MustCompile(`^shell .*focus=launcher$`)); got == nil {
		t.Fatal("OwnLine did not match shell line")
	}
	if got := OwnLine(dump, regexp.MustCompile(`shell .*focus=1$`)); got != nil {
		t.Fatalf("OwnLine matched transcript/log line: %v", got)
	}
	if m := OwnLine(dump, DumpPhase); m == nil || m[1] != "Running(host=phone)" {
		t.Fatalf("DumpPhase = %v", m)
	}
	if m := OwnLine(dump, DumpReboots); m == nil || m[1] != "2" {
		t.Fatalf("DumpReboots = %v", m)
	}
}

func TestTabLineReturnsLastMatch(t *testing.T) {
	dump := "|1| val=first\n|2| val=other\n|1| val=second\n"
	m := TabLine(dump, 1, regexp.MustCompile(`^val=(\w+)$`))
	if m == nil || m[1] != "second" {
		t.Fatalf("TabLine = %v, want second", m)
	}
	if got := TabLine(dump, 3, regexp.MustCompile(`val=`)); got != nil {
		t.Fatalf("TabLine for missing tab = %v", got)
	}
}

func TestVMUpAndWindows(t *testing.T) {
	if !VMUp("state=Running phase=Running\n") {
		t.Error("expected Running to be up")
	}
	if !VMUp("state=Starting phase=Booting\n") {
		t.Error("expected Starting to be up")
	}
	if VMUp("state=Stopped phase=Stopped\n") {
		t.Error("expected Stopped not to be up")
	}
	dump := "gui window 10 'App' app=org.example.App launch=1\n" +
		"gui window 11 'Other' app=org.example.Other launch=2\n" +
		"gui window 12 'App 2' app=org.example.App launch=3\n"
	got := Windows(dump, "org.example.App")
	want := map[string]bool{"10": true, "12": true}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("Windows = %v, want %v", got, want)
	}
}

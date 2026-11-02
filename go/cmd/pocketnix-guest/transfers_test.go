package main

import (
	"os"
	"path/filepath"
	"testing"
)

func TestMoveIntoKeepsExistingFiles(t *testing.T) {
	inbox, dest := t.TempDir(), t.TempDir()
	must := func(err error) {
		t.Helper()
		if err != nil {
			t.Fatal(err)
		}
	}
	must(os.WriteFile(filepath.Join(dest, "a.png"), []byte("old"), 0o644))
	// Named as it came, not as it landed in the inbox.
	src := filepath.Join(inbox, "a (3).png")
	must(os.WriteFile(src, []byte("new"), 0o644))
	got, err := moveInto(src, dest, "a.png")
	must(err)
	if got != filepath.Join(dest, "a (1).png") {
		t.Errorf("moved to %s", got)
	}
	if b, _ := os.ReadFile(filepath.Join(dest, "a.png")); string(b) != "old" {
		t.Errorf("replaced the existing file: %q", b)
	}
	if _, err := os.Stat(src); !os.IsNotExist(err) {
		t.Errorf("the source stayed: %v", err)
	}
}

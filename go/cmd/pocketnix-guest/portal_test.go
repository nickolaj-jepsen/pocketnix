//go:build !remote

package main

import (
	"slices"
	"testing"

	"github.com/godbus/dbus/v5"
)

func TestFilterTypes(t *testing.T) {
	// As godbus decodes them off the wire: structs are []any.
	rules := func(r ...[]any) [][]any { return r }
	filters := dbus.MakeVariantWithSignature([][]any{
		{"Images", rules([]any{uint32(1), "image/png"}, []any{uint32(0), "*.jpg"})},
		{"Text", rules([]any{uint32(1), "text/plain"})},
	}, dbus.ParseSignatureMust("a(sa(us))"))
	if got := filterTypes(map[string]dbus.Variant{"filters": filters}); !slices.Equal(got, []string{"image/png", "image/jpeg", "text/plain"}) {
		t.Errorf("all filters = %q", got)
	}
	current := dbus.MakeVariantWithSignature([]any{"Text", rules([]any{uint32(1), "text/plain"})}, dbus.ParseSignatureMust("(sa(us))"))
	if got := filterTypes(map[string]dbus.Variant{"filters": filters, "current_filter": current}); !slices.Equal(got, []string{"text/plain"}) {
		t.Errorf("current filter = %q", got)
	}
	// A pattern without a type can't be said to Android's picker: show everything.
	all := dbus.MakeVariantWithSignature([][]any{{"All", rules([]any{uint32(0), "*"})}}, dbus.ParseSignatureMust("a(sa(us))"))
	if got := filterTypes(map[string]dbus.Variant{"filters": all}); got != nil {
		t.Errorf("a bare glob = %q", got)
	}
}

func TestSaveName(t *testing.T) {
	if n := saveName(map[string]dbus.Variant{"current_name": dbus.MakeVariant("a.txt")}); n != "a.txt" {
		t.Errorf("current_name gave %q", n)
	}
	if n := saveName(map[string]dbus.Variant{"current_file": dbus.MakeVariant([]byte("/home/u/b.odt\x00"))}); n != "b.odt" {
		t.Errorf("current_file gave %q", n)
	}
	if n := saveName(nil); n != "untitled" {
		t.Errorf("nothing gave %q", n)
	}
}

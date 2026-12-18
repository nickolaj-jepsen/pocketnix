package main

import (
	"errors"
	"slices"
	"testing"

	"github.com/nickolaj-jepsen/pocketnix/go/internal/protocol"
)

func TestAskRequest(t *testing.T) {
	req, err := askRequest([]string{"--title", "Deploy?", "--choice", "yes=Yes, do=it", "--choice", "no", "to", "prod"})
	if err != nil {
		t.Fatal(err)
	}
	if req.Type != protocol.GuestAsk || req.Title != "Deploy?" || req.Body != "to prod" {
		t.Errorf("request = %+v", req)
	}
	want := []protocol.NotifyAction{{Key: "yes", Label: "Yes, do=it"}, {Key: "no", Label: "no"}}
	if !slices.Equal(req.Actions, want) {
		t.Errorf("choices = %+v, want %+v", req.Actions, want)
	}
}

func TestAskUsage(t *testing.T) {
	for name, args := range map[string][]string{
		"no choice":    {"--title", "t", "really?"},
		"no question":  {"--choice", "yes"},
		"unknown flag": {"--choice", "yes", "--timeout", "5", "really?"},
	} {
		if _, err := askRequest(args); !errors.Is(err, errUsage) {
			t.Errorf("%s: %v, want a usage error", name, err)
		}
	}
}

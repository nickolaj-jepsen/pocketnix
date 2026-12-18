package main

import (
	"fmt"
	"strings"

	"github.com/nickolaj-jepsen/pocketnix/go/internal/protocol"
)

// askRequest is the question args ask.
func askRequest(args []string) (protocol.GuestRequest, error) {
	fs := flags("ask")
	title := fs.String("title", "", "")
	var choices listFlag
	fs.Var(&choices, "choice", "")
	if fs.Parse(args) != nil || fs.NArg() == 0 || len(choices) == 0 {
		return protocol.GuestRequest{}, errUsage
	}
	req := protocol.GuestRequest{Type: protocol.GuestAsk, Title: *title, Body: strings.Join(fs.Args(), " ")}
	for _, c := range choices {
		key, label, _ := strings.Cut(c, "=")
		if label == "" {
			label = key
		}
		req.Actions = append(req.Actions, protocol.NotifyAction{Key: key, Label: label})
	}
	return req, nil
}

// askCommand asks on the phone and prints the key of the choice. Dying closes
// the socket, which withdraws the question.
func askCommand(args []string) error {
	req, err := askRequest(args)
	if err != nil {
		return err
	}
	reply, err := call(req)
	if err != nil {
		return err
	}
	fmt.Println(reply.Text)
	return nil
}

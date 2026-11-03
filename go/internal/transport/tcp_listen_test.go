//go:build !remote

package transport

import "testing"

func TestListenTCP(t *testing.T) {
	l, err := Listen("tcp:127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer l.Close()
	c, err := Dial("tcp:" + l.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	c.Close()
}

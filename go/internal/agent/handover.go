package agent

import (
	"encoding/json"
	"log"
	"net"
	"strconv"

	"github.com/nickolaj-jepsen/pocketnix/go/internal/protocol"
)

// handOver gives c, whose Hello was line and negotiated v, to the backend
// ([Handover]). The app gets the backend's Hello, or an error here: Dial's own
// code when it has one, and otherwise [protocol.CodeUnavailable]. A backend
// that takes the stream and drops it ends the stream with no answer.
func (s *Server) handOver(c net.Conn, backend Handover, stream string, line []byte, v int) {
	g, err := backend.Dial(s.config())
	if err != nil {
		if protocol.CodeOf(err) == "" {
			err = protocol.WithCode(protocol.CodeUnavailable, err)
		}
		rejectErr(c, err)
		return
	}
	defer g.Close()
	hello, err := helloAt(line, v)
	if err == nil {
		err = sendConn(g, hello, c)
	}
	if err != nil {
		log.Printf("handing stream %q over: %v", stream, err)
		rejectErr(c, protocol.WithCode(protocol.CodeUnavailable, err))
	}
}

// helloAt is the Hello JSON line with its "version" set to v. Fields this
// agent doesn't know stay for the backend.
func helloAt(line []byte, v int) ([]byte, error) {
	var fields map[string]json.RawMessage
	if err := json.Unmarshal(line, &fields); err != nil {
		return nil, err
	}
	fields["version"] = json.RawMessage(strconv.Itoa(v))
	out, err := json.Marshal(fields)
	if err != nil {
		return nil, err
	}
	return append(out, '\n'), nil
}

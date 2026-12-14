package agent

// Attached reports whether terminal session tab has a stream attached: a
// dropped stream detaches it only once the agent reads the drop.
func (s *Server) Attached(tab string) bool {
	ses := s.terminal.session(tab)
	if ses == nil {
		return false
	}
	ses.mu.Lock()
	defer ses.mu.Unlock()
	return ses.att != nil
}

// Exited reports whether session tab's program has exited with all its output in the ring.
func (s *Server) Exited(tab string) bool {
	ses := s.terminal.session(tab)
	if ses == nil {
		return false
	}
	ses.mu.Lock()
	defer ses.mu.Unlock()
	return ses.done
}

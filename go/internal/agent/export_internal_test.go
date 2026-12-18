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
	return ses.life.stream() != nil
}

// Exited reports whether session tab's program has exited with all its output in the ring.
func (s *Server) Exited(tab string) bool {
	ses := s.terminal.session(tab)
	if ses == nil {
		return false
	}
	ses.mu.Lock()
	defer ses.mu.Unlock()
	return ses.life.done
}

// ExpiryArmed reports whether session tab has a detached-time limit counting.
func (s *Server) ExpiryArmed(tab string) bool {
	ses := s.terminal.session(tab)
	if ses == nil {
		return false
	}
	ses.mu.Lock()
	defer ses.mu.Unlock()
	return ses.limit != nil
}

// Watchers is how many watch streams are open.
func (s *Server) Watchers() int {
	s.mu.Lock()
	defer s.mu.Unlock()
	return len(s.watchers)
}

// Inhibited has the agent take who for the guest's only sleep inhibitor.
func (s *Server) Inhibited(who string) {
	s.wakes.setInhibitors([]inhibitor{{What: "sleep", Who: who, Mode: "block"}})
}

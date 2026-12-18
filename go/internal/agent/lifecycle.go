package agent

import "time"

// lifecycle is where one session is between its start and its end: whether a
// stream is attached, whether its program or its tab is gone, and whether a
// detached-time limit counts. Told what happened, it answers what to do about
// it; it does no I/O, takes no lock and runs no timer.
//
// An event that may detach the session takes when a limit starting at it
// ends, zero with no limit set.
type lifecycle struct {
	att *attachment // nil while detached
	// legacy: its stream's app doesn't serve TerminalReattachVersion, so the
	// session is that stream's alone.
	legacy bool
	done   bool // the program exited and its output is all in the ring
	hungUp bool // the tab is gone: nothing reattaches
	gone   bool // forgotten: its place is given back
	// limitEnd is when a session still detached ends; zero while no limit counts.
	limitEnd time.Time
}

// todo is what an event leaves the session to do. The zero todo is nothing.
type todo struct {
	end      *attachment // a replaced stream to close
	sendExit *attachment // the stream to send the program's exit to, then [lifecycle.exitSent]
	disarm   bool        // stop the limit's timer
	arm      time.Time   // when non-zero, start a timer to call [lifecycle.limitReached] then
	hangUp   bool        // hang the program up
	forget   bool        // drop the session and give its place back
}

// refusal is why a session takes no reattach.
type refusal int

const (
	refusedNot    refusal = iota
	refusedEnding         // its tab is gone
	refusedLegacy         // it ends with its stream
)

func newLifecycle(a *attachment, legacy bool) lifecycle {
	return lifecycle{att: a, legacy: legacy}
}

// stream is the stream the session's output goes to, nil while detached.
func (l *lifecycle) stream() *attachment { return l.att }

func (l *lifecycle) refusal() refusal {
	switch {
	case l.hungUp:
		return refusedEnding
	case l.legacy:
		return refusedLegacy
	}
	return refusedNot
}

// attach makes a the session's stream, unless the program has exited: then a
// only gets the exit. The session must not refuse a reattach.
func (l *lifecycle) attach(a *attachment) todo {
	if l.done {
		return todo{end: l.att, sendExit: a}
	}
	d := todo{end: l.att, disarm: l.disarm()}
	l.att = a
	return d
}

// lost is a's stream ending without a word. A legacy session's stream was its
// tab; any other is left detached for a reattach.
func (l *lifecycle) lost(a *attachment, limitEnd time.Time) todo {
	if l.att != a {
		return todo{}
	}
	l.att = nil
	if l.legacy {
		return l.closeAsked()
	}
	return l.arm(limitEnd)
}

// closeAsked is the session's tab closing.
func (l *lifecycle) closeAsked() todo {
	first := !l.hungUp
	l.hungUp = true
	return todo{hangUp: first}
}

// exited is the program's exit, with all its output in the ring.
func (l *lifecycle) exited(limitEnd time.Time) todo {
	l.done = true
	if l.att != nil {
		return todo{sendExit: l.att}
	}
	return l.keepExit(limitEnd)
}

// exitSent is the outcome of sending the exit to a. One that didn't reach the
// app is kept for a reattach, when there can be one.
func (l *lifecycle) exitSent(a *attachment, delivered bool, limitEnd time.Time) todo {
	if l.att == a {
		l.att = nil
	}
	if delivered || l.legacy {
		return l.forget()
	}
	return l.keepExit(limitEnd)
}

// limitReached is a limit's timer running at now. One that a reattach stopped
// too late finds no limit, or a later detach's, which is left to count.
func (l *lifecycle) limitReached(now time.Time) todo {
	if l.limitEnd.IsZero() || now.Before(l.limitEnd) {
		return todo{}
	}
	hangUp := l.closeAsked().hangUp
	d := l.forget()
	d.hangUp = hangUp
	return d
}

// keepExit leaves the exit of a detached session for a reattach, or forgets
// the session when its tab is gone.
func (l *lifecycle) keepExit(limitEnd time.Time) todo {
	if l.hungUp {
		return l.forget()
	}
	return l.arm(limitEnd)
}

// arm starts a detached session's limit; one already counting goes on.
func (l *lifecycle) arm(limitEnd time.Time) todo {
	if limitEnd.IsZero() || !l.limitEnd.IsZero() || l.att != nil || l.hungUp || l.gone {
		return todo{}
	}
	l.limitEnd = limitEnd
	return todo{arm: limitEnd}
}

func (l *lifecycle) forget() todo {
	if l.gone {
		return todo{}
	}
	l.gone = true
	return todo{forget: true, disarm: l.disarm()}
}

// disarm ends the limit and reports whether one counted.
func (l *lifecycle) disarm() bool {
	counted := !l.limitEnd.IsZero()
	l.limitEnd = time.Time{}
	return counted
}

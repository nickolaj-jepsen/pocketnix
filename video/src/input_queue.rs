//! The app's input on its way to the desktop, in the app's order. An `ime` can go nowhere and have to
//! go again (video/AGENTS.md), so what comes after one waits until it's known to have landed.

use pocketnix_common::ime::Ime;
use std::collections::VecDeque;

use crate::proto::{Input, TouchEvent};

/// How often an `ime` goes again before the input behind it goes on without it: a client that
/// commits all the time could cross every one.
const MAX_RESENDS: u32 = 8;

#[derive(Debug, PartialEq)]
pub enum Queued {
    /// With the stream's size and scale when it came, which its position is in.
    Input(Input, (u32, u32, f64)),
    Touch(TouchEvent, (u32, u32)),
    Text(String),
    Layout {
        layout: String,
        variant: String,
    },
    /// One [Ime::pieces] of an `ime`; `last` when no more of it follows.
    Ime {
        piece: Ime,
        last: bool,
    },
}

struct InFlight {
    check: u32,
    piece: Ime,
    last: bool,
    crossed: bool,
}

#[derive(Default)]
pub struct InputQueue {
    items: VecDeque<Queued>,
    /// The `ime` last sent, until the answer to the sync after it.
    in_flight: Option<InFlight>,
    /// Counts what went in flight, and so the syncs.
    checks: u32,
    resends: u32,
}

impl InputQueue {
    pub fn push(&mut self, item: Queued) {
        self.items.push_back(item);
    }

    pub fn push_ime(&mut self, ime: Ime) {
        let mut pieces = ime.pieces().into_iter().peekable();
        while let Some(piece) = pieces.next() {
            self.push(Queued::Ime { piece, last: pieces.peek().is_none() });
        }
    }

    /// The next item to carry out, or None while there is nothing, or an `ime` to wait for. One that
    /// isn't `wanted`, as its session is over, is left out. After an [Queued::Ime] comes a sync, whose
    /// answer goes to [Self::checked] with the number [Self::check] has.
    pub fn next(&mut self, wanted: impl Fn(&Ime) -> bool) -> Option<Queued> {
        if self.in_flight.is_some() {
            return None;
        }
        loop {
            let item = self.items.pop_front()?;
            if let Queued::Ime { piece, last } = &item {
                if !wanted(piece) {
                    continue;
                }
                self.checks = self.checks.wrapping_add(1);
                self.in_flight =
                    Some(InFlight { check: self.checks, piece: piece.clone(), last: *last, crossed: false });
            }
            return Some(item);
        }
    }

    pub fn check(&self) -> u32 {
        self.checks
    }

    /// A `done` of the input method's: a commit it crossed went nowhere.
    pub fn done(&mut self) {
        if let Some(f) = &mut self.in_flight {
            f.crossed = true;
        }
    }

    /// The compositor has read everything up to sync `check`. Returns the serial of an `ime` that is
    /// now known to have landed whole.
    pub fn checked(&mut self, check: u32) -> Option<u32> {
        let InFlight { piece, last, crossed, .. } = self.in_flight.take_if(|f| f.check == check)?;
        if !crossed {
            self.resends = 0;
            return last.then_some(piece.serial);
        }
        if self.resends < MAX_RESENDS {
            self.resends += 1;
            self.items.push_front(Queued::Ime { piece, last });
            return None;
        }
        eprintln!("an ime went nowhere {} times: dropped", MAX_RESENDS + 1);
        self.resends = 0;
        let mut dropped = last;
        while !dropped && let Some(Queued::Ime { last, .. }) = self.items.front() {
            dropped = *last;
            self.items.pop_front();
        }
        None
    }

    /// The stream is over: everything still here, to be carried out at once.
    pub fn drain(&mut self) -> VecDeque<Queued> {
        self.resends = 0;
        if let Some(InFlight { piece, last, crossed: true, .. }) = self.in_flight.take() {
            self.items.push_front(Queued::Ime { piece, last });
        }
        std::mem::take(&mut self.items)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const SIZE: (u32, u32, f64) = (100, 100, 1.0);

    fn ime(serial: u32, commit: &str) -> Ime {
        Ime { session: 1, serial, commit: commit.into(), ..Default::default() }
    }

    fn key(key: u32, pressed: bool) -> Queued {
        Queued::Input(Input::Key { key, pressed }, SIZE)
    }

    /// What the queue gives before it waits, `ime`s by their commit.
    fn given(q: &mut InputQueue) -> Vec<String> {
        given_in(q, 1)
    }

    fn given_in(q: &mut InputQueue, session: u32) -> Vec<String> {
        std::iter::from_fn(|| q.next(|m| m.session == session)).map(name).collect()
    }

    fn name(item: Queued) -> String {
        match item {
            Queued::Ime { piece, .. } => piece.commit,
            Queued::Input(Input::Key { key, pressed }, _) => format!("{key} {pressed}"),
            Queued::Text(text) => text,
            other => format!("{other:?}"),
        }
    }

    #[test]
    fn input_goes_at_once_with_no_ime_before_it() {
        let mut q = InputQueue::default();
        q.push(key(28, true));
        q.push(Queued::Text("a".into()));
        assert_eq!(given(&mut q), ["28 true", "a"]);
    }

    #[test]
    fn what_follows_an_ime_waits_until_it_landed() {
        let mut q = InputQueue::default();
        q.push_ime(ime(1, "one"));
        q.push_ime(ime(2, "two"));
        q.push(key(28, true));
        q.push(Queued::Text("typed".into()));
        assert_eq!(given(&mut q), ["one"]);
        assert_eq!(q.checked(q.check()), Some(1));
        // The client's answer to the first crossed the second.
        assert_eq!(given(&mut q), ["two"]);
        q.done();
        assert_eq!(q.checked(q.check()), None);
        assert_eq!(given(&mut q), ["two"]);
        assert_eq!(q.checked(q.check()), Some(2));
        assert_eq!(given(&mut q), ["28 true", "typed"]);
    }

    #[test]
    fn a_long_ime_has_landed_with_its_last_piece() {
        let mut q = InputQueue::default();
        q.push_ime(ime(7, &"a".repeat(5000)));
        q.push(key(28, true));
        assert_eq!(given(&mut q), ["a".repeat(4083)]);
        assert_eq!(q.checked(q.check()), None);
        assert_eq!(given(&mut q), ["a".repeat(917)]);
        assert_eq!(q.checked(q.check()), Some(7));
        assert_eq!(given(&mut q), ["28 true"]);
    }

    #[test]
    fn the_end_of_the_session_lets_the_rest_go_on() {
        let mut q = InputQueue::default();
        q.push_ime(ime(1, "one"));
        q.push_ime(ime(2, "two"));
        q.push(key(28, true));
        assert_eq!(given(&mut q), ["one"]);
        q.done();
        assert_eq!(q.checked(q.check()), None);
        assert_eq!(given_in(&mut q, 2), ["28 true"]);
    }

    #[test]
    fn an_ime_that_never_lands_doesnt_hold_the_rest_forever() {
        let mut q = InputQueue::default();
        q.push_ime(ime(1, &"a".repeat(5000)));
        q.push(key(28, true));
        for _ in 0..9 {
            assert_eq!(given(&mut q), ["a".repeat(4083)]);
            q.done();
            assert_eq!(q.checked(q.check()), None);
        }
        assert_eq!(given(&mut q), ["28 true"]);
    }

    #[test]
    fn the_end_of_the_stream_lets_everything_out_in_order() {
        let mut q = InputQueue::default();
        for (serial, commit) in [(1, "one"), (2, "two")] {
            q.push_ime(ime(serial, commit));
        }
        q.push(key(28, true));
        q.push(key(28, false));
        assert_eq!(given(&mut q), ["one"]);
        let late = q.check();
        assert_eq!(q.drain().into_iter().map(name).collect::<Vec<_>>(), ["two", "28 true", "28 false"]);

        // The answer to the old stream's sync says nothing of the new one's `ime`.
        q.push_ime(ime(1, "new"));
        assert_eq!(given(&mut q), ["new"]);
        assert_eq!(q.checked(late), None);
        assert_eq!(given(&mut q), [""; 0]);
        assert_eq!(q.checked(q.check()), Some(1));
    }

    #[test]
    fn an_ime_known_to_have_gone_nowhere_goes_again_at_the_end_of_the_stream() {
        let mut q = InputQueue::default();
        q.push_ime(ime(1, "one"));
        given(&mut q);
        q.done();
        assert_eq!(q.drain().into_iter().map(name).collect::<Vec<_>>(), ["one"]);
    }
}

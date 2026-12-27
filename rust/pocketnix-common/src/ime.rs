//! The `ime` message (docs/gui-protocol.md, Text input), and cutting one up for Wayland.

use serde::Deserialize;

/// The largest message libwayland and wayland-rs take; a longer one ends the connection.
const MAX_MESSAGE: usize = 4096;
/// What a message of one string has besides its text: the header, the length and a NUL.
const OVERHEAD: usize = 8 + 4 + 1;
/// The longest `commit_string`, and the longest `preedit_string`, which has two integers more.
const MAX_COMMIT: usize = MAX_MESSAGE - OVERHEAD;
const MAX_PREEDIT: usize = MAX_COMMIT - 8;

#[derive(Clone, Debug, Default, Deserialize, PartialEq)]
#[serde(default, rename_all = "camelCase")]
pub struct Ime {
    pub session: u32,
    pub serial: u32,
    pub delete_before: u32,
    pub delete_after: u32,
    pub commit: String,
    pub preedit: String,
    pub preedit_cursor_begin: Option<i32>,
    pub preedit_cursor_end: Option<i32>,
}

impl Ime {
    /// The same edit as ones whose strings each fit a Wayland message, to be sent in order; mostly
    /// just itself. The first deletes and the last has the preedit, cut short if it's too long.
    pub fn pieces(mut self) -> Vec<Ime> {
        // A Wayland string ends at a NUL, and wayland-rs panics on one inside.
        self.commit.retain(|c| c != '\0');
        self.preedit.retain(|c| c != '\0');
        let cut = fitting(&self.preedit, MAX_PREEDIT);
        self.preedit.truncate(cut);
        for cursor in [&mut self.preedit_cursor_begin, &mut self.preedit_cursor_end] {
            *cursor = cursor.map(|c| c.min(cut as i32));
        }
        let mut pieces = Vec::new();
        while self.commit.len() > MAX_COMMIT {
            let rest = self.commit.split_off(fitting(&self.commit, MAX_COMMIT));
            pieces.push(Ime {
                session: self.session,
                serial: self.serial,
                delete_before: std::mem::take(&mut self.delete_before),
                delete_after: std::mem::take(&mut self.delete_after),
                commit: std::mem::replace(&mut self.commit, rest),
                ..Default::default()
            });
        }
        pieces.push(self);
        pieces
    }
}

/// The most bytes of `text`, up to `max`, that end between characters.
fn fitting(text: &str, max: usize) -> usize {
    (0..=max)
        .rev()
        .find(|i| text.is_char_boundary(*i))
        .unwrap_or(0)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn an_edit_that_fits_stays_whole() {
        let ime = Ime {
            session: 1,
            serial: 2,
            delete_before: 3,
            commit: "a".repeat(4083),
            preedit: "b".repeat(4075),
            preedit_cursor_begin: Some(4075),
            ..Default::default()
        };
        assert_eq!(ime.clone().pieces(), [ime]);
    }

    #[test]
    fn a_long_commit_splits_between_characters() {
        let commit = "é語".repeat(2000);
        let ime = Ime {
            delete_before: 1,
            delete_after: 2,
            commit: commit.clone(),
            preedit: "p".into(),
            ..Default::default()
        };
        let pieces = ime.pieces();
        assert!(pieces.iter().all(|p| p.commit.len() <= 4083));
        assert_eq!(
            pieces.iter().map(|p| p.commit.as_str()).collect::<String>(),
            commit
        );
        let deletes: Vec<_> = pieces
            .iter()
            .map(|p| (p.delete_before, p.delete_after))
            .collect();
        assert_eq!(deletes, [(1, 2), (0, 0), (0, 0)]);
        let preedits: Vec<_> = pieces.iter().map(|p| p.preedit.as_str()).collect();
        assert_eq!(preedits, ["", "", "p"]);
    }

    #[test]
    fn a_preedit_too_long_shows_its_beginning() {
        let ime = Ime {
            preedit: "語".repeat(2000),
            preedit_cursor_begin: Some(6000),
            preedit_cursor_end: Some(3),
            ..Default::default()
        };
        let [piece] = ime.pieces().try_into().unwrap();
        assert_eq!(piece.preedit, "語".repeat(1358));
        let cursor = (piece.preedit_cursor_begin, piece.preedit_cursor_end);
        assert_eq!(cursor, (Some(4074), Some(3)));
    }
}

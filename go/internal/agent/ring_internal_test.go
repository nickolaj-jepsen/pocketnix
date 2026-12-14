package agent

import "testing"

func TestRingKeepsTheLatestBytesAtTheirOffsets(t *testing.T) {
	r := ring{size: 8}
	for _, step := range []struct {
		write    string
		since    int64
		want     string
		wantFrom int64
	}{
		{"abc", 0, "abc", 0},
		{"", 1, "bc", 1},
		{"defghij", 0, "cdefghij", 2},
		{"", 5, "fghij", 5},
		{"", 10, "", 10},
		{"0123456789ABCDEFGHIJ", 3, "CDEFGHIJ", 22},
		{"kl", 25, "FGHIJkl", 25},
	} {
		r.write([]byte(step.write))
		got, from := r.since(step.since)
		if string(got) != step.want || from != step.wantFrom {
			t.Errorf("after %q, since(%d) = %q from %d; want %q from %d", step.write, step.since, got, from, step.want, step.wantFrom)
		}
	}
}

// A write past the ring while it grows leaves it whole.
func TestRingSkippedWhileGrowing(t *testing.T) {
	r := ring{size: 8}
	r.write([]byte("ab"))
	r.write([]byte("0123456789"))
	if got, from := r.since(0); string(got) != "23456789" || from != 4 {
		t.Errorf("since(0) = %q from %d; want %q from 4", got, from, "23456789")
	}
	r.write([]byte("x"))
	if got, from := r.since(0); string(got) != "3456789x" || from != 5 {
		t.Errorf("since(0) = %q from %d; want %q from 5", got, from, "3456789x")
	}
}

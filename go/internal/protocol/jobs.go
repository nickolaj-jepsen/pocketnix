package protocol

// Job is a systemd unit of the guest's that the app starts the VM to run, with
// a [TypeJobRun], once Conditions hold and IntervalSeconds have passed.
type Job struct {
	Name string `json:"name"`
	// Conditions are [JobCharging] and [JobUnmetered], all of which must hold;
	// empty is any time.
	Conditions []string `json:"conditions"`
	// IntervalSeconds is the least time between runs.
	IntervalSeconds int64 `json:"intervalSeconds"`
	// LimitSeconds is when the agent stops the unit, counted from its start.
	LimitSeconds int64 `json:"limitSeconds"`
}

// JobState is where the run Ref of Job is. Once its Phase is final
// ([JobRunning] is the one that isn't), it stays as it is.
type JobState struct {
	Type  string `json:"type"` // "job-state"
	Job   string `json:"job"`
	Ref   string `json:"ref"`
	Phase string `json:"phase"`
	// Log is why, for [JobFailed] and [JobOverrun]: the unit's last journal
	// lines, or else what systemd said.
	Log []string `json:"log,omitempty"`
}

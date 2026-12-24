package protocol

// The phone and the guest's power and network (docs/configuration.md,
// Power and Phone state): the guest asks the phone to stay awake, and the phone
// tells the guest what it's on.

// Wake says whether something in the guest holds a logind sleep or idle
// inhibitor (mode block), which the app answers with a wake lock.
type Wake struct {
	Type    string       `json:"type"` // "wake"
	Held    bool         `json:"held"`
	Holders []WakeHolder `json:"holders"`
}

// WakeHolder is one inhibitor that keeps the phone awake, as logind lists it.
type WakeHolder struct {
	Who string `json:"who"`
	Why string `json:"why,omitempty"`
}

// HostState is the phone's state as the guest may want it.
type HostState struct {
	// TimeZone is a tz database id, such as Europe/Copenhagen.
	TimeZone string `json:"timeZone,omitempty"`
	// Online is a validated default network; Metered is that network's.
	Online  bool `json:"online"`
	Metered bool `json:"metered"`
	// Charging is on external power, charging or full.
	Charging   bool `json:"charging"`
	BatteryLow bool `json:"batteryLow"`
	PowerSave  bool `json:"powerSave"`
	// Dark is Android's dark theme, or nil when the app doesn't say.
	Dark *bool `json:"dark,omitempty"`
	// StorageAvailable is how many more bytes the phone lets the guest's
	// disk take (its free space less a reserve), or nil when the app doesn't
	// say. The agent caps the root filesystem's free space at it.
	StorageAvailable *int64 `json:"storageAvailable,omitempty"`
	// Connected is the agent's: an app is connected and the rest is
	// current. Without one, the agent reports offline and not charging.
	Connected bool `json:"connected"`
}

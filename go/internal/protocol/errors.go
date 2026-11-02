package protocol

import (
	"errors"
	"fmt"
)

// CodeError is an error with an error code (the Code* constants), which the
// agent sends as [Error].Code or [GuestReply].Code. Its text is Err's.
type CodeError struct {
	Code string
	Err  error
}

func (e *CodeError) Error() string     { return e.Err.Error() }
func (e *CodeError) Unwrap() error     { return e.Err }
func (e *CodeError) ErrorCode() string { return e.Code }

// Errorf formats an error, as [fmt.Errorf] does, that carries code.
func Errorf(code, format string, args ...any) error {
	return &CodeError{Code: code, Err: fmt.Errorf(format, args...)}
}

// WithCode gives err code, keeping its text and chain; a nil err stays nil.
func WithCode(code string, err error) error {
	if err == nil {
		return nil
	}
	return &CodeError{Code: code, Err: err}
}

// CodeOf is the code of the first [CodeError] or [RemoteError] in err's
// chain, or "" when there is none.
func CodeOf(err error) string {
	var c interface{ ErrorCode() string }
	if errors.As(err, &c) {
		return c.ErrorCode()
	}
	return ""
}

// HasCode reports whether err carries code.
func HasCode(err error, code string) bool { return code != "" && CodeOf(err) == code }

package xhttp

import (
	"context"
	"errors"
	"io"
	"strings"
	"testing"

	"github.com/metacubex/http"
)

func TestBuildURLSplitsPathAndQueryWithoutPercentEncodingQuestionMark(t *testing.T) {
	cfg := &Config{
		Host: "cdn.example.com",
		Path: "/xhttp?ed=2048&token=abc",
	}
	u := cfg.BuildURL()
	if u.Path != "/xhttp/" {
		t.Fatalf("Path = %q, want %q", u.Path, "/xhttp/")
	}
	if u.RawQuery != "ed=2048&token=abc" {
		t.Fatalf("RawQuery = %q, want %q", u.RawQuery, "ed=2048&token=abc")
	}
	if strings.Contains(u.String(), "%3F") {
		t.Fatalf("URL %q must not percent-encode '?' as %%3F", u.String())
	}
}

type stubRoundTripper func(*http.Request) (*http.Response, error)

func (f stubRoundTripper) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }

func TestDialStreamUpPropagatesRealUploadErrorToWriter(t *testing.T) {
	uploadErr := errors.New("upstream upload reset")
	downReady := make(chan struct{})
	downloadRT := stubRoundTripper(func(r *http.Request) (*http.Response, error) {
		pr, _ := io.Pipe()
		close(downReady)
		return &http.Response{
			StatusCode: http.StatusOK,
			Status:     "200 OK",
			Body:       pr,
			Header:     make(http.Header),
			Request:    r,
		}, nil
	})
	uploadRT := stubRoundTripper(func(r *http.Request) (*http.Response, error) {
		return nil, uploadErr
	})

	client, err := NewClient(
		&Config{Host: "example.com", Path: "/xhttp", Mode: "stream-up"},
		func() http.RoundTripper { return uploadRT },
		func() http.RoundTripper { return downloadRT },
		false,
	)
	if err != nil {
		t.Fatalf("NewClient: %v", err)
	}
	defer client.Close()

	conn, err := client.DialStreamUp(context.Background())
	if err != nil {
		t.Fatalf("DialStreamUp: %v", err)
	}
	defer conn.Close()
	<-downReady

	// Wait until the background upload goroutine fails and closes the reader end of the pipe;
	// writing on conn must surface the underlying uploadErr rather than generic io.ErrClosedPipe.
	var writeErr error
	for i := 0; i < 50; i++ {
		_, writeErr = conn.Write([]byte("payload"))
		if writeErr != nil {
			break
		}
	}
	if !errors.Is(writeErr, uploadErr) {
		t.Fatalf("conn.Write err = %v, want %v", writeErr, uploadErr)
	}
}

// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package libtailscale

import (
	"os"
	"testing"
	"time"

	"github.com/tailscale/wireguard-go/tun"
)

type shutdownTestDevice struct {
	tun.Device
	reading, closing, closed chan struct{}
	allowClose               <-chan struct{}
}

func newShutdownTestDevice(allowClose <-chan struct{}) *shutdownTestDevice {
	return &shutdownTestDevice{
		reading:    make(chan struct{}),
		closing:    make(chan struct{}),
		closed:     make(chan struct{}),
		allowClose: allowClose,
	}
}

func (d *shutdownTestDevice) Read([]byte, []tun.ReadPacket) (int, error) {
	close(d.reading)
	<-d.closed
	return 0, os.ErrClosed
}

func (d *shutdownTestDevice) Events() <-chan tun.Event { return nil }

func (d *shutdownTestDevice) Close() error {
	close(d.closing)
	if d.allowClose != nil {
		<-d.allowClose
	}
	close(d.closed)
	return nil
}

func TestMultiTUNShutdownDuringReplacement(t *testing.T) {
	wait := func(name string, done <-chan struct{}) {
		t.Helper()
		select {
		case <-done:
		case <-time.After(5 * time.Second):
			t.Fatalf("timed out waiting for %s", name)
		}
	}
	d := newTUNDevices()
	allowClose := make(chan struct{})
	first := newShutdownTestDevice(allowClose)
	d.add(first)
	readDone := make(chan struct{})
	go func() {
		d.Read(nil, nil)
		close(readDone)
	}()
	wait("the original read", first.reading)

	replacement := newShutdownTestDevice(nil)
	d.add(replacement)
	wait("the original writer to start retiring", first.closing)
	shutdownDone := make(chan struct{})
	go func() {
		d.Shutdown()
		close(shutdownDone)
	}()
	wait("the queued replacement to close", replacement.closed)
	close(allowClose)
	wait("the original read to return", readDone)
	wait("shutdown to finish", shutdownDone)

	next := newShutdownTestDevice(nil)
	d.add(next)
	if err := d.Close(); err != nil {
		t.Fatal(err)
	}
	wait("the new idle device to close", next.closed)
}

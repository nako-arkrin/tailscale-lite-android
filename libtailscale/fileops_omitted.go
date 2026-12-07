// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

//go:build ts_omit_taildrop

package libtailscale

import "tailscale.com/ipn/ipnlocal"

func (*App) configureTaildrop(*ipnlocal.LocalBackend) {}

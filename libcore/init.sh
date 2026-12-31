#!/usr/bin/env bash
set -e
# gomobile init would replace the pinned gobind with @latest.
mkdir -p "$(go env GOPATH)/pkg/gomobile"
go install github.com/sagernet/gomobile/cmd/{gomobile,gobind}@v0.1.13

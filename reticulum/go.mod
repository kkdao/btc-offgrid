module github.com/kkdao/btc-offgrid/reticulum

go 1.26.1

require github.com/thatSFguy/reticulum-go v0.10.0

require (
	github.com/vmihailenco/msgpack/v5 v5.4.1 // indirect
	github.com/vmihailenco/tagparser/v2 v2.0.0 // indirect
	golang.org/x/crypto v0.55.0 // indirect
	golang.org/x/mobile v0.0.0-20261210021432-8278c22f72ca // indirect
	golang.org/x/mod v0.44.0 // indirect
	golang.org/x/sync v0.25.0 // indirect
	golang.org/x/tools v0.54.0 // indirect
)

// prepare.sh puts the pinned source there, changed for this app.
replace github.com/thatSFguy/reticulum-go => ./build/reticulum-go

tool (
	golang.org/x/mobile/cmd/gobind
	golang.org/x/mobile/cmd/gomobile
)

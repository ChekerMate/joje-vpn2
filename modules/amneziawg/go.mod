module github.com/ChekerMate/joje-vpn2/modules/amneziawg

go 1.27.5

// amneziawg-go is pinned to an exact release tag (2026-12-21). Its UAPI
// obfuscation fields move between protocol generations (1.0/1.5/2.0/
// 3.0/3.1), so never float this. CI runs `go mod tidy` to materialize
// go.sum from this pin.
require github.com/amnezia-vpn/amneziawg-go/v3 v3.1.20261221

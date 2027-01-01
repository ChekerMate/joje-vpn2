module github.com/ChekerMate/joje-vpn2/modules/warp

go 1.27.5

// usque is pinned to an exact commit (2026-12-13, "register: feat: Add
// --key-type to enroll P-384 device keys"); its api/ package is explicitly
// unstable upstream, so never float this. CI runs `go mod tidy` to
// materialize go.sum from these pins.
require (
	github.com/Diniboy1123/usque v0.0.0-20261213205028-671805cc9fd5
	golang.zx2c4.com/wireguard v0.0.0-20261024220952-b3bc704ef0ee
)

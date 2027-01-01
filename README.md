# جوجه VPN ۲ 🐣

اپ VPN چندموتوره فارسی/RTL با Kotlin + Jetpack Compose، رابط تیره به سبک ExpressVPN.
سریع و سبک برای گوشی‌های میان‌رده (arm64).

## امکانات
- صفحه خانه: نقشه تیره آفلاین، دکمه پاور بزرگ، «محافظت شده + تایمر»، بنر کمترین پینگ، سرعت واقعی دانلود/آپلود
- کانفیگ رایگان: ساب‌های داخلی (xsparvin، 0xRadikal ایران، IwanaVeePN) با رفرش ساعتی، تست پینگ واقعی روی خط کاربر (Scout)، اتصال به بهترین + یادگیری محلی شبکه
- ایمپورت کانفیگ/اشتراک: vless/trojan/vmess/ss/hysteria2/tuic/naive/wireguard/amneziawg/openvpn و لینک اشتراک BPB
- هسته‌ها: sing-box (مالک TUN، libbox در CI)، WireGuard واقعی، OpenVPN، پل hev-socks5-tunnel؛ بقیه موتورها مرحله‌ای دوتا‌دوتا (WARP/MASQUE، AmneziaWG، Psiphon، Lantern، Tor، Firefox/Arman، MasterDNS، VayDNS، thefeed، Xray برای پارامترهای PattNG، NaiveProxy…)
- دانلودر گیت‌هاب: لیست ریلیز/فایل و دانلود سورس پروژه از داخل اپ
- لاگ عیب‌یابی فارسی با دکمه کپی؛ هیچ کانفیگ/کلیدی لاگ نمی‌شود

نکته MahsaNG: کانفیگ‌های اهدایی MahsaNG از سرور مرکزی و رمزنگاری‌شده‌اند و استخراج/بازنشرشان درست نیست؛ معادل قانونی‌اش همین بخش کانفیگ رایگان با ساب‌های عمومی و Scout است.

## رابط کاربری
چیدمان صفحه خانه (کارت اتصال + شبکه آیکون موتورها + داک پایین) با الهام از
MLM VPN (mlmvpn/mlmvpn_android، GPLv3) طراحی شده؛ پیاده‌سازی، آیکون‌ها و کد
کاملاً خودمان است و چیزی از آن پروژه کپی نشده.

## ساخت
GitHub Actions: libbox با gomobile (arm64) + Gradle assembleRelease.

## Donate
SOL/USDT (Solana): `DQM8neQdx1rnCTsjQDJEj2gNrXjYoewkcVdvptoqm3c3`
[Solana Pay](solana:DQM8neQdx1rnCTsjQDJEj2gNrXjYoewkcVdvptoqm3c3)

## لایسنس و انتساب
GPL-3.0. sing-box (SagerNet)، WireGuard، MLM VPN و Aimobix (ایده چندموتوره، بدون کپی کد)،
arman-vpn-client (Firefox VPN)، PattNG (پارامترهای ضد DPI)، thefeed. جزئیات در NOTICE.md.

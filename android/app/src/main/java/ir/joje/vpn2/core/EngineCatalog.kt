package ir.joje.vpn2.core

/**
 * Catalog of connection engines/methods, inspired by the multi-engine idea of
 * MLM VPN (https://github.com/mlmvpn/mlmvpn_android, GPLv3, original developer:
 * mlmvpn). No MLM code is copied here; this is an original reimplementation of
 * the catalog concept for Joje VPN. Status is honest per engine.
 */
enum class EngineStatus(val fa: String) {
    REAL("✅ واقعی در این برنامه"),
    CONFIG("⚠️ کانفیگ ساخته/بررسی می‌شود، هسته بومی به‌زودی"),
    OWN_ACCOUNT("🔑 با اکانت/کانفیگ خودت"),
    EXTERNAL("🔗 برنامه جدا — از قبل نصب کن"),
    PLANNED("🛠 در برنامه آینده"),
}

data class Engine(val name: String, val fa: String, val status: EngineStatus)

object EngineCatalog {
    val engines = listOf(
        Engine("Xray / V2Ray", "ماژول دانلودی ۱۲ مگ؛ پارامترهای PattNG (fm/cs/fp) را پاس می‌دهد", EngineStatus.REAL),
        Engine("sing-box", "همان پروتکل‌ها + Hysteria2/TUIC؛ مالک TUN، روش اصلی ما (BPB)", EngineStatus.REAL),
        Engine("WireGuard", "سریع و ساده؛ خامش راحت شناسایی می‌شود", EngineStatus.REAL),
        Engine("OpenVPN", "ماژول دانلودی؛ فایل .ovpn خودت، هسته OpenVPN3 مالک TUN می‌شود و sing-box در این اتصال کنار می‌رود؛ روی سرور واقعی تست نشده", EngineStatus.OWN_ACCOUNT),
        Engine("AmneziaWG", "ماژول دانلودی؛ کانفیگ .conf خودت با Jc/Jmin/Jmax و S1-S4 و H1-H4 و I1-I5، handshake واقعی بررسی می‌شود", EngineStatus.REAL),
        Engine("WARP / MASQUE", "ماژول دانلودی ۵ مگ؛ ثبت رایگان WARP، بدون انتخاب کشور", EngineStatus.REAL),
        Engine("Outline", "کلید ss:// خودت", EngineStatus.CONFIG),
        Engine("Proton VPN", "سرور رایگان با اکانت خودت، پروتکل Stealth", EngineStatus.EXTERNAL),
        Engine("Windscribe", "با اکانت خودت", EngineStatus.OWN_ACCOUNT),
        Engine("Firefox / Arman", "ماژول دانلودی؛ ورود با اکانت فایرفاکس خودت در داشبورد هسته، Guardian ProxyPass روی Fastly، فقط پورت‌های 80/443/8080/8443 و ۵۰ گیگ در ماه؛ کلاینت غیررسمی موزیلا", EngineStatus.OWN_ACCOUNT),
        Engine("Psiphon", "چندپروتکلی برای فیلترینگ شدید؛ داخل اپ فقط با کانفیگ اسپانسر صادرشده از تیم Psiphon (sponsor@psiphon.ca)، فعلاً اپ جدا", EngineStatus.EXTERNAL),
        Engine("Tor + Snowflake", "ماژول دانلودی؛ بریج Snowflake داخلی، کند ولی آخرین راه — بوت‌استرپ تا ۲ دقیقه طول می‌کشد", EngineStatus.REAL),
        Engine("Lantern", "اپ جدا؛ داخل جوجه VPN اجرا نمی‌شود (کلیدهای بک‌اندش عمومی نیست). از گوگل‌پلی یا lantern.io نصبش کن؛ APK ارسالی از چت را نصب نکن", EngineStatus.EXTERNAL),
        Engine("Geph", "موتور ضدفیلتر جدا", EngineStatus.EXTERNAL),
        Engine("URnetwork", "شبکه همتا‌به‌همتا", EngineStatus.EXTERNAL),
        Engine("Ceno", "مرورگر همتا‌به‌همتا", EngineStatus.EXTERNAL),
        Engine("Cloudflare Panel / BPB", "پنل Worker خودت روی Cloudflare؛ کانفیگش را اینجا بچسبان", EngineStatus.CONFIG),
        Engine("GitHub Tunnel", "سرور ابری روی اکانت GitHub خودت", EngineStatus.PLANNED),
        Engine("Telegram Proxy", "پروکسی تلگرام روی Cloudflare خودت", EngineStatus.PLANNED),
        Engine("Clean-IP Scanner", "اسکن آی‌پی تمیز Cloudflare و رتبه‌بندی با پینگ واقعی", EngineStatus.REAL),
        Engine("Scout (تست همه روش‌ها)", "همه کانفیگ‌ها را روی خط خودت تست و رتبه‌بندی می‌کند", EngineStatus.REAL),
        Engine("Adaptive / FLUX-like", "مسابقه چند مسیر و انتخاب بهترین برای هر برنامه", EngineStatus.PLANNED),
        Engine("Smart Iran Routing", "سایت‌های ایرانی مستقیم، بقیه از تونل (در خروجی sing-box)", EngineStatus.CONFIG),
        Engine("Game Booster", "انتخاب مسیر کم‌پینگ برای بازی + DNS ضدتحریم", EngineStatus.PLANNED),
        Engine("Config Studio", "پنل کاربر/حجم/زمان روی Worker خودت", EngineStatus.PLANNED),
        Engine("hev-socks5-tunnel", "پل TUN به SOCKS برای همه موتورهای بعدی", EngineStatus.CONFIG),
        Engine("mihomo / Clash.Meta", "ماژول دانلودی ۱۷ مگ؛ کانفیگ Clash YAML خودت (پروکسی/گروه/قانون)، SOCKS محلی و TUN با sing-box؛ هسته فورک flint از mihomo است، بیلد رسمی MetaCubeX نیست", EngineStatus.OWN_ACCOUNT),
        Engine("MasterDnsVPN", "ماژول DNS ملی؛ دامنه و سرور خودت روی UDP/53 لازم دارد، اتصال واقعی با CONNECT تست می‌شود", EngineStatus.OWN_ACCOUNT),
        Engine("VayDNS / dnstt", "همان ماژول DNS ملی؛ dnstt با حالت سازگار VayDNS، سرور خودت + کلید عمومی", EngineStatus.OWN_ACCOUNT),
        Engine("Slipstream", "داخل خود اپ باندل شده (دانلود اجرایی روی اندروید نمی‌شود)؛ سرور و دامنه خودت لازم دارد", EngineStatus.OWN_ACCOUNT),
        Engine("thefeed", "ماژول دانلودی؛ خواندن کانال تلگرام و X و پیام رمزنگاری‌شده فقط با DNS در قطع کامل، کانفیگ‌های عمومی داخلی؛ VPN نیست", EngineStatus.REAL),
        Engine("NaiveProxy", "داخل sing-box/libbox هست (with_naive_outbound)؛ لینک naive:// یا naive+https:// بچسبان، ماژول جدا لازم نیست", EngineStatus.REAL),
        Engine("SSH / SOCKS5 دستی", "با سرور خودت؛ ssh://user:pass@host بچسبان، کلید سرور اول تأیید می‌شود", EngineStatus.REAL),
        Engine("OpenConnect", "ماژول دانلودی مالک TUN؛ AnyConnect/GlobalProtect/Pulse با سرور و اکانت خودت، SAML ندارد، روی سرور واقعی تست نشده", EngineStatus.OWN_ACCOUNT),
        Engine("IKEv2 strongSwan", "⚠️ هنوز داخل اپ وصل نمی‌شود؛ فقط کتابخانه بومی ساخته شده — برای IKEv2 از اپ رسمی strongSwan استفاده کن", EngineStatus.EXTERNAL),
        Engine("دانلودر گیت‌هاب", "ریلیز و سورس پروژه از داخل اپ", EngineStatus.REAL),
        Engine("Gereh-like Messenger", "پیام‌رسان گوشی‌به‌گوشی بدون سرور", EngineStatus.PLANNED),
    )

    fun render(): String = engines.joinToString("\n\n") { "• ${it.name} — ${it.status.fa}\n  ${it.fa}" }
}

package app.tunely.data

/**
 * Phone parts that talk to a device nearby over Wi-Fi or Wi-Fi Direct: wireless display, casting and
 * file sharing. They don't work from inside a VPN, so they stay out of it while "Local network goes
 * direct" is on, unless the user gave one a connection of its own.
 *
 * The manifest has to name each of them under <queries>, or Android 11+ says it isn't installed.
 *
 * Google Play services, which does Cast and Quick Share on most phones, is not here on purpose: that
 * would take sign-in and all its other traffic out of the VPN too. It is covered by allowBypass() in
 * TunelyVpnService, which lets an app that asks for the Wi-Fi network by itself have it. Files by Google
 * only opens that Quick Share, so it goes like all other apps.
 */
object LocalWifiApps {
    val packages: Set<String> = setOf(
        // Google: Cast and Google Home, printing over Wi-Fi
        "com.google.android.apps.chromecast.app",
        "com.android.bips",
        // Miracast on Qualcomm phones
        "com.qualcomm.wfd.service",
        // Samsung: Smart View, Quick Share, Wi-Fi Direct
        "com.samsung.android.smartmirroring",
        "com.samsung.android.audiomirroring",
        "com.samsung.android.app.sharelive",
        "com.samsung.android.aware.service",
        "com.samsung.android.mdx.kit",
        "com.samsung.android.allshare.service.mediashare",
        "com.samsung.android.allshare.service.fileshare",
        "com.sec.android.app.wfdbroker",
        "com.sec.android.app.withtv",
        // Xiaomi: Cast, Mi Share, ShareMe
        "com.milink.service",
        "com.mitv.milinkservice",
        "com.xiaomi.miplay_client",
        "com.xiaomi.mi_connect_service",
        "com.miui.mishare.connectivity",
        "com.xiaomi.midrop",
        // Oppo, Realme, OnePlus: Screencast, Oppo Share, PC Connect
        "com.oplus.cast",
        "com.heytap.cast",
        "com.android.dlna.service",
        "com.coloros.oshare",
        "com.oplus.linker",
        "com.oplus.synergy",
        "com.heytap.accessory",
        // Vivo: EasyShare, Vivo Share
        "com.vivo.easyshare",
        "com.vivo.share",
        // Huawei and Honor: Wireless Projection, Huawei Share, Wi-Fi Direct
        "com.huawei.android.airsharing",
        "com.huawei.android.mirrorshare",
        "com.huawei.android.instantshare",
        "com.huawei.nearby",
        "com.huawei.android.wfdft",
        "com.hihonor.android.mirrorshare",
        "com.hihonor.android.instantshare",
        "com.hihonor.nearby",
        "com.hihonor.android.wfdft",
        "com.huawei.android.wfdirect",
        // Tecno, Infinix, Itel; LG
        "com.transsion.connectx.mirror.source",
        "com.lge.wfd.spmirroring.source",
        "com.lge.wfds.service.v3",
    )
}

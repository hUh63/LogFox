package com.f0x1d.logfox.net.dns

import java.util.Locale

/**
 * Offline list of "who is this domain", used to colour the capture list.
 *
 * The tunnel only sees names, so this is a best-effort local database: a suffix match against a
 * hand-curated list of ad / tracking / video hosts plus a couple of obvious name based hints.
 * Matching is done on label boundaries (the name is equal to the suffix or ends with
 * `.suffix`) so that `notads.com` is not reported as an ad network while `ads.example.com` is.
 */
object DomainVendorDb {

    class Classification(val vendor: String?, val category: DnsCategory)

    private class Rule(val suffix: String, val vendor: String, val category: DnsCategory)

    private val RULES: List<Rule> = listOf(
        // --- ads ---
        Rule("doubleclick.net", "Google Ads", DnsCategory.AD),
        Rule("googlesyndication.com", "Google Ads", DnsCategory.AD),
        Rule("googleadservices.com", "Google Ads", DnsCategory.AD),
        Rule("adservice.google.com", "Google Ads", DnsCategory.AD),
        Rule("2mdn.net", "Google Ads", DnsCategory.AD),
        Rule("adsystem.com", "Amazon Ads", DnsCategory.AD),
        Rule("adnxs.com", "AppNexus", DnsCategory.AD),
        Rule("gdt.qq.com", "Tencent Ads", DnsCategory.AD),
        Rule("e.qq.com", "Tencent Ads", DnsCategory.AD),
        Rule("pgdt.gtimg.cn", "Tencent Ads", DnsCategory.AD),
        Rule("pos.baidu.com", "Baidu Union", DnsCategory.AD),
        Rule("cpro.baidu.com", "Baidu Union", DnsCategory.AD),
        Rule("mobads.baidu.com", "Baidu Union", DnsCategory.AD),
        Rule("pangle.io", "Pangle", DnsCategory.AD),
        Rule("pangolin-sdk-toutiao.com", "Pangle", DnsCategory.AD),
        Rule("mbridge.com", "Mintegral", DnsCategory.AD),
        Rule("mintegral.com", "Mintegral", DnsCategory.AD),
        Rule("mintegral.net", "Mintegral", DnsCategory.AD),
        Rule("unityads.unity3d.com", "Unity Ads", DnsCategory.AD),
        Rule("applovin.com", "AppLovin", DnsCategory.AD),
        Rule("applvn.com", "AppLovin", DnsCategory.AD),
        Rule("ironsrc.com", "ironSource", DnsCategory.AD),
        Rule("ironsrc.mobi", "ironSource", DnsCategory.AD),
        Rule("supersonicads.com", "ironSource", DnsCategory.AD),
        Rule("vungle.com", "Vungle", DnsCategory.AD),
        Rule("mopub.com", "MoPub", DnsCategory.AD),
        Rule("inmobi.com", "InMobi", DnsCategory.AD),
        Rule("adsuyi.cn", "AdSuyi", DnsCategory.AD),
        Rule("sigmob.com", "Sigmob", DnsCategory.AD),
        Rule("sigmob.cn", "Sigmob", DnsCategory.AD),
        Rule("tapjoy.com", "Tapjoy", DnsCategory.AD),
        Rule("chartboost.com", "Chartboost", DnsCategory.AD),
        Rule("adcolony.com", "AdColony", DnsCategory.AD),
        Rule("fyber.com", "Fyber", DnsCategory.AD),
        Rule("moatads.com", "Oracle Moat", DnsCategory.AD),
        Rule("criteo.com", "Criteo", DnsCategory.AD),
        Rule("criteo.net", "Criteo", DnsCategory.AD),
        Rule("ads.oppomobile.com", "OPPO Ads", DnsCategory.AD),
        Rule("ads.vivo.com.cn", "vivo Ads", DnsCategory.AD),
        Rule("ads.huawei.com", "Huawei Ads", DnsCategory.AD),

        // --- trackers / analytics ---
        Rule("google-analytics.com", "Google Analytics", DnsCategory.TRACKER),
        Rule("googletagmanager.com", "Google Tag Manager", DnsCategory.TRACKER),
        Rule("app-measurement.com", "Firebase Analytics", DnsCategory.TRACKER),
        Rule("firebaselogging-pa.googleapis.com", "Firebase", DnsCategory.TRACKER),
        Rule("firebaseinstallations.googleapis.com", "Firebase", DnsCategory.TRACKER),
        Rule("crashlytics.com", "Crashlytics", DnsCategory.TRACKER),
        Rule("appsflyer.com", "AppsFlyer", DnsCategory.TRACKER),
        Rule("appsflyersdk.com", "AppsFlyer", DnsCategory.TRACKER),
        Rule("adjust.com", "Adjust", DnsCategory.TRACKER),
        Rule("branch.io", "Branch", DnsCategory.TRACKER),
        Rule("kochava.com", "Kochava", DnsCategory.TRACKER),
        Rule("singular.net", "Singular", DnsCategory.TRACKER),
        Rule("tensquare.io", "Tensquare", DnsCategory.TRACKER),
        Rule("mixpanel.com", "Mixpanel", DnsCategory.TRACKER),
        Rule("amplitude.com", "Amplitude", DnsCategory.TRACKER),
        Rule("segment.com", "Segment", DnsCategory.TRACKER),
        Rule("segment.io", "Segment", DnsCategory.TRACKER),
        Rule("flurry.com", "Flurry", DnsCategory.TRACKER),
        Rule("umeng.com", "Umeng", DnsCategory.TRACKER),
        Rule("umengcloud.com", "Umeng", DnsCategory.TRACKER),
        Rule("bugly.qq.com", "Bugly", DnsCategory.TRACKER),
        Rule("beacon.qq.com", "Tencent Beacon", DnsCategory.TRACKER),
        Rule("sentry.io", "Sentry", DnsCategory.TRACKER),
        Rule("instabug.com", "Instabug", DnsCategory.TRACKER),
        Rule("appcenter.ms", "App Center", DnsCategory.TRACKER),
        Rule("newrelic.com", "New Relic", DnsCategory.TRACKER),
        Rule("scorecardresearch.com", "Comscore", DnsCategory.TRACKER),
        Rule("quantserve.com", "Quantcast", DnsCategory.TRACKER),
        Rule("krxd.net", "Salesforce DMP", DnsCategory.TRACKER),
        Rule("demdex.net", "Adobe Analytics", DnsCategory.TRACKER),
        Rule("omtrdc.net", "Adobe Analytics", DnsCategory.TRACKER),
        Rule("mistat.xiaomi.com", "Xiaomi Analytics", DnsCategory.TRACKER),
        Rule("tracking.miui.com", "Xiaomi Analytics", DnsCategory.TRACKER),
        Rule("metrics.data.hicloud.com", "Huawei Analytics", DnsCategory.TRACKER),

        // --- video ---
        Rule("googlevideo.com", "YouTube", DnsCategory.VIDEO),
        Rule("ytimg.com", "YouTube", DnsCategory.VIDEO),
        Rule("yt3.ggpht.com", "YouTube", DnsCategory.VIDEO),
        Rule("video.xx.fbcdn.net", "Facebook Video", DnsCategory.VIDEO),
        Rule("bilivideo.com", "Bilibili", DnsCategory.VIDEO),
        Rule("bilivideo.cn", "Bilibili", DnsCategory.VIDEO),
        Rule("hdslb.com", "Bilibili CDN", DnsCategory.VIDEO),
        Rule("douyinvod.com", "Douyin Video", DnsCategory.VIDEO),
        Rule("douyincdn.com", "Douyin CDN", DnsCategory.VIDEO),
        Rule("yximgs.com", "Kuaishou CDN", DnsCategory.VIDEO),
        Rule("kwimgs.com", "Kuaishou CDN", DnsCategory.VIDEO),
        Rule("iqiyipic.com", "iQIYI", DnsCategory.VIDEO),
        Rule("video.iqiyi.com", "iQIYI", DnsCategory.VIDEO),
        Rule("v.qq.com", "Tencent Video", DnsCategory.VIDEO),
        Rule("video.qq.com", "Tencent Video", DnsCategory.VIDEO),
    )

    private val BY_SUFFIX: Map<String, Rule> = RULES.associateBy { it.suffix }

    /** A label that gives the content away even when the CDN host itself is unknown. */
    private val VIDEO_LABELS = setOf(
        "video", "videos", "vod", "hls", "m3u8", "stream", "streaming", "live",
    )

    fun classify(qname: String): Classification {
        val name = qname.trim().trimEnd('.').lowercase(Locale.ROOT)
        if (name.isEmpty()) return Classification(null, DnsCategory.NORMAL)

        // Walk the name from the most specific suffix up: the first match wins, so
        // `ad.doubleclick.net` and `doubleclick.net` can carry different vendors later on
        var candidate = name
        while (true) {
            val rule = BY_SUFFIX[candidate]
            if (rule != null) return Classification(rule.vendor, rule.category)

            val dot = candidate.indexOf('.')
            if (dot < 0) break
            candidate = candidate.substring(dot + 1)
        }

        if (name.split('.').any { it in VIDEO_LABELS }) return Classification(null, DnsCategory.VIDEO)

        return Classification(null, DnsCategory.NORMAL)
    }
}

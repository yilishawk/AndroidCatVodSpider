package com.github.catvod.spider;

/**
 * 小苹果影视盒子 —— 苹果源（csp_LiteApple）
 *
 * 来源：j.haotv.app/jar/hsj9.jar 里 classes.dex 反编译的 LiteApple.java，
 * 字符串经 AES-GCM(a2.m259, key=f1^f2) 解出，全部接口实测通过。
 *
 * API 根：http://su.haotv.site        （明文 HTTP，无鉴权/CSRF）
 * 播放根：http://s1.xpgtv.netnb.suadio.store/m3u8
 * 实测：分类 5 个（电影/连续剧/综艺/动漫/直播）；详情 urls[].url 是 base64 播放串；
 *       拼成 .m3u8 后返回标准 TS 分片直链。
 *
 * 配置：api=csp_LiteApple
 */
public class LiteApple extends AppleVodBase {

    @Override
    protected String base() {
        return "http://su.haotv.site";
    }

    @Override
    protected String media() {
        return "http://s1.xpgtv.netnb.suadio.store/m3u8";
    }

    @Override
    protected String lineName() {
        return "苹果源";
    }
}

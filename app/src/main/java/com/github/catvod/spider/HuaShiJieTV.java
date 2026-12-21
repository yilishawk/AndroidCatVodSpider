package com.github.catvod.spider;

/**
 * 小苹果影视盒子 —— 华视界（csp_Huashijie，jar 内定制版）
 *
 * 注意：这与项目里已有的 HuaShiJie.java（旧域名 api.huashijie.tv）是不同版本。
 * 本类来自 j.haotv.app/jar/hsj9.jar 里的 Huashijie.java，
 * 字符串经 XOR(a.a(byte[],byte[])) 解出，全部接口实测通过。
 *
 * API 根：https://huashijie.tv       （明文 HTTPS，无鉴权/CSRF）
 * 播放根：http://s1.xpgtv.netubuntu.store/m3u8
 * 实测：首页 101KB / 分类 3.8KB / 列表 24KB / 搜索 18KB，code=200；
 *       播放根与 LiteApple 的 CDN 是同一套（两个别名都返回同样的 m3u8）。
 *
 * 配置：api=csp_HuaShiJieTV
 */
public class HuaShiJieTV extends AppleVodBase {

    @Override
    protected String base() {
        return "https://huashijie.tv";
    }

    @Override
    protected String media() {
        return "http://s1.xpgtv.netubuntu.store/m3u8";
    }

    @Override
    protected String lineName() {
        return "华视界";
    }
}

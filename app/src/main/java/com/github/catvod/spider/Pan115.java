package com.github.catvod.spider;

import android.content.Context;
import android.text.TextUtils;

import com.github.catvod.api.Pan115Api;
import com.github.catvod.bean.Result;
import com.github.catvod.bean.Vod;
import com.github.catvod.crawler.Spider;

import java.util.ArrayList;
import java.util.List;

public class Pan115 extends Spider {

    @Override
    public void init(Context context, String extend) throws Exception {
        Pan115Api.get().setCookie(extend);
    }

    @Override
    public String detailContent(List<String> ids) throws Exception {
        return Result.string(Pan115Api.get().getVod(ids.get(0)));
    }

    @Override
    public String playerContent(String flag, String id, List<String> vipFlags) throws Exception {
        return Pan115Api.get().playerContent(id.split("\\+\\+"));
    }

    public String detailContentVodPlayFrom(List<String> ids, int index) {
        List<String> from = new ArrayList<>();
        for (int i = 1; i <= ids.size(); i++) from.add(String.format("115原画#%02d_%02d", i, index));
        return TextUtils.join("$$$", from);
    }

    public String detailContentVodPlayUrl(List<String> ids) {
        List<String> urls = new ArrayList<>();
        for (String id : ids) {
            try {
                Vod vod = Pan115Api.get().getVod(id);
                urls.add(vod == null ? "" : vod.getVodPlayUrl());
            } catch (Exception e) {
                urls.add("");
            }
        }
        return TextUtils.join("$$$", urls);
    }
}

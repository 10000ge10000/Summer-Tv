package com.github.tvbox.osc.ui.adapter;

import android.text.TextUtils;
import android.widget.ImageView;

import com.chad.library.adapter.base.BaseQuickAdapter;
import com.chad.library.adapter.base.BaseViewHolder;
import com.github.tvbox.osc.R;
import com.github.tvbox.osc.api.ApiConfig;
import com.github.tvbox.osc.bean.Movie;
import com.github.tvbox.osc.bean.SourceBean;
import com.github.tvbox.osc.util.HawkConfig;
import com.github.tvbox.osc.util.ImgUtil;
import com.orhanobut.hawk.Hawk;

import java.util.ArrayList;
import me.jessyan.autosize.utils.AutoSizeUtils;
public class SearchAdapter extends BaseQuickAdapter<Movie.Video, BaseViewHolder> {
    public interface QualityLabelProvider {
        String getLabel(Movie.Video item);
    }

    private QualityLabelProvider qualityLabelProvider;

    public SearchAdapter() {
        super(Hawk.get(HawkConfig.SEARCH_VIEW, 0) == 0 ? R.layout.item_search_lite : R.layout.item_search, new ArrayList<>());
    }

    public void setQualityLabelProvider(QualityLabelProvider provider) {
        this.qualityLabelProvider = provider;
    }

    @Override
    protected void convert(BaseViewHolder helper, Movie.Video item) {
        SourceBean source = ApiConfig.get().getSource(item.sourceKey);
        String sourceName = source == null ? "" : source.getName();
        String quality = qualityLabelProvider == null ? "" : qualityLabelProvider.getLabel(item);
        String note = item.note == null ? "" : item.note.trim();
        String badge = (!TextUtils.isEmpty(quality) && !TextUtils.isEmpty(note))
                ? (quality + " · " + note)
                : (!TextUtils.isEmpty(quality) ? quality : note);
        // lite
        if (Hawk.get(HawkConfig.SEARCH_VIEW, 0) == 0) {
            helper.setText(R.id.tvName, String.format("%s  %s %s %s", sourceName, item.name, item.type == null ? "" : item.type, badge));
        } else {// with preview
            helper.setText(R.id.tvName, item.name);
            helper.setText(R.id.tvSite, sourceName);
            helper.setVisible(R.id.tvNote, !TextUtils.isEmpty(badge));
            if (!TextUtils.isEmpty(badge)) {
                helper.setText(R.id.tvNote, badge);
            }
            ImageView ivThumb = helper.getView(R.id.ivThumb);
            if (!TextUtils.isEmpty(item.pic)) {
                // takagen99 : Use Glide instead
                ImgUtil.load(item.pic, ivThumb, 14);
            } else {
                ivThumb.setImageResource(R.drawable.img_loading_placeholder);
            }
        }
    }
}

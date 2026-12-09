package com.github.tvbox.osc.update;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.content.FileProvider;

import com.github.tvbox.osc.R;
import com.github.tvbox.osc.ui.dialog.BaseDialog;
import com.github.tvbox.osc.ui.dialog.TipDialog;
import com.github.tvbox.osc.util.LOG;

import java.io.File;
import java.util.Locale;

/**
 * 应用内更新流程：检查 → 弹窗确认 → 应用内流式下载与 SHA-256 校验 → 拉起系统安装器覆盖安装。
 *
 * <p>下载失败或极端电视机型无法拉起系统安装器时，提供降级「浏览器下载」兜底。
 * 每次进程生命周期内只自动提示一次，避免打断用户。
 */
public final class UpdateManager {

    private static boolean promptedThisSession;
    /** 本进程内是否已经发起过自动检查 */
    private static boolean autoCheckStarted;

    private UpdateManager() {
    }

    /** 进入首页时静默检查，只有发现新版本才提示 */
    public static void checkOnHome(final Activity activity) {
        if (activity == null || activity.isFinishing() || promptedThisSession || autoCheckStarted) return;
        if (!com.github.tvbox.osc.ui.dialog.DisclaimerDialog.isAccepted()) return;
        String endpoint = activity.getString(R.string.update_check_url);
        if (endpoint == null || endpoint.trim().isEmpty()) return;
        autoCheckStarted = true;

        UpdateChecker.check(endpoint.trim(), new UpdateChecker.Callback() {
            @Override
            public void onUpdateAvailable(UpdateInfo info) {
                if (activity.isFinishing() || promptedThisSession) return;
                promptedThisSession = true;
                promptUpdate(activity, info);
            }

            @Override
            public void onNoUpdate() {
            }
        });
    }

    /** 关于页"检查更新"：手动触发，无更新或失败时给出提示 */
    public static void checkManually(final Activity activity) {
        if (activity == null || activity.isFinishing()) return;
        String endpoint = activity.getString(R.string.update_check_url);
        Toast.makeText(activity, R.string.update_checking, Toast.LENGTH_SHORT).show();
        UpdateChecker.check(endpoint == null ? null : endpoint.trim(), new UpdateChecker.Callback() {
            @Override
            public void onUpdateAvailable(UpdateInfo info) {
                if (activity.isFinishing()) return;
                promptedThisSession = true;
                promptUpdate(activity, info);
            }

            @Override
            public void onNoUpdate() {
                if (!activity.isFinishing()) {
                    Toast.makeText(activity, R.string.update_latest, Toast.LENGTH_SHORT).show();
                }
            }

            @Override
            public void onCheckFailed() {
                if (!activity.isFinishing()) {
                    Toast.makeText(activity, R.string.update_failed, Toast.LENGTH_LONG).show();
                }
            }
        });
    }

    private static void promptUpdate(final Activity activity, final UpdateInfo info) {
        StringBuilder message = new StringBuilder();
        message.append(activity.getString(R.string.update_found, info.versionName));
        if (info.releaseNote != null && !info.releaseNote.trim().isEmpty()) {
            message.append("\n\n").append(info.releaseNote.trim());
        }
        message.append("\n\n").append(activity.getString(R.string.update_download_hint));
        String left = info.forceUpdate ? "退出" : "稍后";
        final TipDialog[] holder = new TipDialog[1];
        holder[0] = new TipDialog(activity, message.toString(), left,
                activity.getString(R.string.update_go_download),
                new TipDialog.OnListener() {
                    @Override
                    public void left() {
                        holder[0].dismiss();
                        if (info.forceUpdate) {
                            activity.finish();
                        }
                    }

                    @Override
                    public void right() {
                        holder[0].dismiss();
                        startInAppUpdate(activity, info);
                    }

                    @Override
                    public void cancel() {
                    }
                });
        holder[0].show();
    }

    /** 启动应用内下载弹窗：显示进度条与取消按钮，校验通过后自动拉起安装 */
    public static void startInAppUpdate(final Activity activity, final UpdateInfo info) {
        if (activity == null || activity.isFinishing() || info == null) return;

        final BaseDialog progressDialog = new BaseDialog(activity);
        progressDialog.setCancelable(false);
        progressDialog.setCanceledOnTouchOutside(false);

        int padH = dp(activity, 28);
        int padV = dp(activity, 24);
        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(padH, padV, padH, padV);
        root.setMinimumWidth(dp(activity, 360));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor("#12161C"));
        bg.setCornerRadius(dp(activity, 14));
        bg.setStroke(dp(activity, 1), Color.parseColor("#26FFFFFF"));
        root.setBackground(bg);

        TextView titleView = new TextView(activity);
        titleView.setText(activity.getString(R.string.update_downloading_title, info.versionName));
        titleView.setTextColor(Color.parseColor("#F5F7FA"));
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        root.addView(titleView);

        final TextView detailView = new TextView(activity);
        detailView.setText(R.string.update_downloading_prepare);
        detailView.setTextColor(Color.parseColor("#A8B0BA"));
        detailView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        LinearLayout.LayoutParams detailLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        detailLp.topMargin = dp(activity, 12);
        root.addView(detailView, detailLp);

        final ProgressBar progressBar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(100);
        progressBar.setIndeterminate(true);
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(activity, 10));
        barLp.topMargin = dp(activity, 14);
        root.addView(progressBar, barLp);

        final TextView cancelBtn = new TextView(activity);
        cancelBtn.setText(R.string.hm_cancel);
        cancelBtn.setTextColor(Color.parseColor("#F5F7FA"));
        cancelBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        cancelBtn.setGravity(Gravity.CENTER);
        cancelBtn.setFocusable(true);
        cancelBtn.setFocusableInTouchMode(true);
        cancelBtn.setPadding(dp(activity, 24), dp(activity, 10), dp(activity, 24), dp(activity, 10));
        GradientDrawable btnBg = new GradientDrawable();
        btnBg.setColor(Color.parseColor("#24FFFFFF"));
        btnBg.setCornerRadius(dp(activity, 8));
        cancelBtn.setBackground(btnBg);
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        btnLp.topMargin = dp(activity, 18);
        btnLp.gravity = Gravity.END;
        root.addView(cancelBtn, btnLp);

        progressDialog.setContentView(root);
        progressDialog.show();
        cancelBtn.requestFocus();

        final UpdateDownloader.DownloadHandle handle = UpdateDownloader.download(activity, info,
                new UpdateDownloader.Callback() {
                    @Override
                    public void onProgress(int percent, long downloadedBytes, long totalBytes) {
                        if (activity.isFinishing()) return;
                        if (percent >= 0 && totalBytes > 0) {
                            progressBar.setIndeterminate(false);
                            progressBar.setProgress(percent);
                            detailView.setText(activity.getString(
                                    R.string.update_downloading_progress,
                                    percent,
                                    formatMb(downloadedBytes),
                                    formatMb(totalBytes)));
                        } else {
                            progressBar.setIndeterminate(true);
                            detailView.setText(activity.getString(
                                    R.string.update_downloading_bytes,
                                    formatMb(downloadedBytes)));
                        }
                    }

                    @Override
                    public void onSuccess(File apkFile) {
                        safeDismiss(progressDialog);
                        if (activity.isFinishing()) return;
                        installApk(activity, apkFile, info);
                    }

                    @Override
                    public void onFailed(String reason) {
                        safeDismiss(progressDialog);
                        if (activity.isFinishing()) return;
                        promptFallbackBrowser(activity, info,
                                activity.getString(R.string.update_download_failed_fallback, reason));
                    }

                    @Override
                    public void onCancelled() {
                        safeDismiss(progressDialog);
                    }
                });

        cancelBtn.setOnClickListener(v -> {
            handle.cancel();
            safeDismiss(progressDialog);
        });
    }

    /** 拉起系统安装器覆盖安装；Android 8.0+ 无权限时引导授权，拉起失败降级浏览器下载 */
    public static void installApk(final Activity activity, final File apkFile, final UpdateInfo info) {
        if (activity == null || activity.isFinishing() || apkFile == null || !apkFile.isFile()) return;

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                && !activity.getPackageManager().canRequestPackageInstalls()) {
            final TipDialog[] holder = new TipDialog[1];
            holder[0] = new TipDialog(activity,
                    activity.getString(R.string.update_install_permission_hint),
                    activity.getString(R.string.hm_cancel),
                    activity.getString(R.string.update_open_settings),
                    new TipDialog.OnListener() {
                        @Override
                        public void left() {
                            holder[0].dismiss();
                        }

                        @Override
                        public void right() {
                            holder[0].dismiss();
                            try {
                                Intent intent = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                        Uri.parse("package:" + activity.getPackageName()));
                                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                                activity.startActivity(intent);
                            } catch (Throwable th) {
                                LOG.e("Open unknown sources settings failed: " + th.getMessage());
                                openDownloadInBrowser(activity, info);
                            }
                        }

                        @Override
                        public void cancel() {
                        }
                    });
            holder[0].show();
            return;
        }

        try {
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            Uri apkUri;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                apkUri = FileProvider.getUriForFile(activity,
                        activity.getPackageName() + ".fileprovider", apkFile);
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } else {
                apkUri = Uri.fromFile(apkFile);
            }
            intent.setDataAndType(apkUri, "application/vnd.android.package-archive");
            activity.startActivity(intent);
        } catch (Throwable th) {
            LOG.e("Launch system installer failed: " + th.getMessage());
            promptFallbackBrowser(activity, info, activity.getString(R.string.update_installer_failed_fallback));
        }
    }

    private static void promptFallbackBrowser(final Activity activity, final UpdateInfo info, String message) {
        if (activity == null || activity.isFinishing() || info == null) return;
        final TipDialog[] holder = new TipDialog[1];
        holder[0] = new TipDialog(activity, message,
                activity.getString(R.string.hm_cancel),
                activity.getString(R.string.update_fallback_browser),
                new TipDialog.OnListener() {
                    @Override
                    public void left() {
                        holder[0].dismiss();
                    }

                    @Override
                    public void right() {
                        holder[0].dismiss();
                        openDownloadInBrowser(activity, info);
                    }

                    @Override
                    public void cancel() {
                    }
                });
        holder[0].show();
    }

    /** 兜底方案：用浏览器打开安装包地址 */
    private static void openDownloadInBrowser(Activity activity, UpdateInfo info) {
        if (info == null || info.apkUrl == null) return;
        String url = UpdateMirrors.candidates(info.apkUrl).get(0) + info.apkUrl;
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(intent);
        } catch (Throwable th) {
            LOG.e("Open download url failed: " + th.getMessage());
            Toast.makeText(activity, activity.getString(R.string.update_no_browser, url), Toast.LENGTH_LONG).show();
        }
    }

    private static void safeDismiss(BaseDialog dialog) {
        try {
            if (dialog != null && dialog.isShowing()) {
                dialog.dismiss();
            }
        } catch (Throwable ignored) {
        }
    }

    private static int dp(Activity activity, int dp) {
        return Math.round(dp * activity.getResources().getDisplayMetrics().density);
    }

    private static String formatMb(long bytes) {
        return String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0));
    }
}

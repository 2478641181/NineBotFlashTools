package com.reawork.tftpatcher;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.AnimatorSet;
import android.animation.ObjectAnimator;
import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;

/**
 * 启动页：只负责开场动画与跳转。
 *
 * 已按需求移除云端版本检查与固件/APK 下载：应用完全离线运行，
 * 不再从 Gitee / GitHub 拉取 version.json 或打开浏览器下载。
 */
public final class SplashActivity extends Activity {
    private boolean transitionStarted;
    private boolean introFinished;
    private boolean mainTransitionScheduled;
    private View contentRoot;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(Color.rgb(3, 4, 6));
        getWindow().setNavigationBarColor(Color.rgb(3, 4, 6));
        contentRoot = createContentView();
        setContentView(contentRoot);
    }

    private View createContentView() {
        FrameLayout root = new FrameLayout(this);
        GradientDrawable background = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                new int[]{
                        Color.rgb(1, 2, 4),
                        Color.rgb(6, 7, 10),
                        Color.rgb(18, 6, 10)
                }
        );
        root.setBackground(background);

        ImageView icon = new ImageView(this);
        icon.setImageResource(R.drawable.app_icon_eye);
        icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        icon.setAlpha(0f);
        icon.setScaleX(0.92f);
        icon.setScaleY(0.92f);
        icon.setTranslationY(dp(-8));
        FrameLayout.LayoutParams iconParams = new FrameLayout.LayoutParams(
                dp(164),
                dp(164),
                Gravity.CENTER
        );
        root.addView(icon, iconParams);

        TextView brand = new TextView(this);
        brand.setText("恶世科技");
        brand.setTextColor(Color.rgb(225, 230, 237));
        brand.setTextSize(18);
        brand.setTypeface(Typeface.create("sans-serif-light", Typeface.NORMAL));
        brand.setLetterSpacing(0.24f);
        brand.setGravity(Gravity.CENTER);
        brand.setAlpha(0f);
        brand.setTranslationY(dp(118));
        brand.setShadowLayer(dp(12), 0f, dp(2), Color.rgb(120, 20, 32));
        root.addView(brand, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
        ));

        root.post(() -> playIntro(icon, brand));
        return root;
    }

    private void playIntro(ImageView icon, TextView brand) {
        ObjectAnimator iconAlpha = ObjectAnimator.ofFloat(icon, View.ALPHA, 0f, 1f);
        iconAlpha.setDuration(920);

        ObjectAnimator iconLift = ObjectAnimator.ofFloat(
                icon,
                View.TRANSLATION_Y,
                dp(-8),
                dp(-32)
        );
        iconLift.setDuration(1180);

        ObjectAnimator iconScaleX = ObjectAnimator.ofFloat(icon, View.SCALE_X, 0.92f, 1f);
        ObjectAnimator iconScaleY = ObjectAnimator.ofFloat(icon, View.SCALE_Y, 0.92f, 1f);
        iconScaleX.setDuration(1080);
        iconScaleY.setDuration(1080);

        ObjectAnimator brandAlpha = ObjectAnimator.ofFloat(brand, View.ALPHA, 0f, 1f);
        brandAlpha.setStartDelay(680);
        brandAlpha.setDuration(760);

        ObjectAnimator brandRise = ObjectAnimator.ofFloat(
                brand,
                View.TRANSLATION_Y,
                dp(128),
                dp(112)
        );
        brandRise.setStartDelay(680);
        brandRise.setDuration(820);

        AnimatorSet intro = new AnimatorSet();
        intro.playTogether(
                iconAlpha,
                iconLift,
                iconScaleX,
                iconScaleY,
                brandAlpha,
                brandRise
        );
        intro.setInterpolator(new DecelerateInterpolator(1.65f));
        intro.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                introFinished = true;
                continueToMain();
            }
        });
        intro.start();
    }

    private void continueToMain() {
        if (!introFinished || transitionStarted || mainTransitionScheduled
                || isFinishing() || isDestroyed()) {
            return;
        }
        mainTransitionScheduled = true;
        contentRoot.postDelayed(() -> {
            if (!isFinishing() && !isDestroyed()) fadeIntoMain(contentRoot);
        }, 330L);
    }

    private void fadeIntoMain(View root) {
        root.animate()
                .alpha(0f)
                .setDuration(320)
                .setInterpolator(new DecelerateInterpolator())
                .withEndAction(this::openMain)
                .start();
    }

    private void openMain() {
        if (transitionStarted || isFinishing() || isDestroyed()) {
            return;
        }
        transitionStarted = true;
        startActivity(new Intent(this, MainActivity.class));
        overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out);
        finish();
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}

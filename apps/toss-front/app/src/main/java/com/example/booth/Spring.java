package com.example.booth;

import android.view.Choreographer;

/**
 * 아주 작은 스프링 물리 애니메이터 (iOS 느낌의 "쫀득한" 움직임용).
 * stiffness 가 클수록 빠르고, dampingRatio 가 1보다 작을수록 통통 튄다.
 */
final class Spring implements Choreographer.FrameCallback {

    interface Listener {
        void onUpdate(float value);
    }

    private float value;
    private float velocity;
    private float target;
    private float stiffness;
    private float dampingRatio;
    private final float epsilon;
    private final Listener listener;
    private Runnable endAction;
    private boolean running;
    private long lastFrameNs;

    Spring(float start, float stiffness, float dampingRatio, Listener listener) {
        this(start, stiffness, dampingRatio, 0.001f, listener);
    }

    Spring(float start, float stiffness, float dampingRatio, float epsilon, Listener listener) {
        this.value = start;
        this.target = start;
        this.stiffness = stiffness;
        this.dampingRatio = dampingRatio;
        this.epsilon = epsilon;
        this.listener = listener;
    }

    Spring config(float stiffness, float dampingRatio) {
        this.stiffness = stiffness;
        this.dampingRatio = dampingRatio;
        return this;
    }

    float value() {
        return value;
    }

    boolean isRunning() {
        return running;
    }

    /** 목표값으로 움직인다. end 는 멈췄을 때 한 번 불린다(없으면 null). */
    void animateTo(float target, Runnable end) {
        this.target = target;
        this.endAction = end;
        if (!running) {
            running = true;
            lastFrameNs = 0;
            Choreographer.getInstance().postFrameCallback(this);
        }
    }

    void animateTo(float target) {
        animateTo(target, null);
    }

    /** 속도를 더해 "툭" 치는 느낌을 준다. */
    void kick(float addVelocity) {
        velocity += addVelocity;
        animateTo(target, endAction);
    }

    /** 애니메이션 없이 바로 그 값으로. */
    void snapTo(float v) {
        cancel();
        value = v;
        target = v;
        velocity = 0;
        listener.onUpdate(v);
    }

    void cancel() {
        if (running) {
            Choreographer.getInstance().removeFrameCallback(this);
            running = false;
        }
        endAction = null;
    }

    @Override
    public void doFrame(long frameTimeNanos) {
        float dt = lastFrameNs == 0 ? 1f / 60f
                : Math.min((frameTimeNanos - lastFrameNs) / 1e9f, 1f / 30f);
        lastFrameNs = frameTimeNanos;

        // 질량 1 스프링, 작은 단계로 나눠 적분해서 안정적으로
        float damping = 2f * dampingRatio * (float) Math.sqrt(stiffness);
        int steps = 8;
        float h = dt / steps;
        for (int i = 0; i < steps; i++) {
            float accel = -stiffness * (value - target) - damping * velocity;
            velocity += accel * h;
            value += velocity * h;
        }

        if (Math.abs(velocity) < epsilon * 10 && Math.abs(value - target) < epsilon) {
            value = target;
            velocity = 0;
            running = false;
            listener.onUpdate(value);
            Runnable end = endAction;
            endAction = null;
            if (end != null) end.run();
            return;
        }
        listener.onUpdate(value);
        Choreographer.getInstance().postFrameCallback(this);
    }
}

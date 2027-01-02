package com.akhm.app.engine;

interface IEngineCallback {
    oneway void onTokenUtf8(long genId, in byte[] utf8Bytes);
    oneway void onSdProgress(int step, int totalSteps, float stepSeconds);
}

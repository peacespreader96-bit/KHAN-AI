package com.akhm.app.engine;

import com.akhm.app.engine.IEngineCallback;

interface IEngineService {
    boolean ping();

    boolean llmLoad(
        String modelPath,
        String mmprojPath,
        int nCtx,
        int nThreads,
        int nThreadsBatch,
        boolean useMmap,
        int nBatch,
        int nUbatch,
        int pollLevel,
        boolean pinGenCluster,
        boolean pinBatchCluster,
        boolean batchAllowLittle,
        int visionMaxTokens
    );

    void llmUnload();
    void llmTrimCache();
    void llmStop(long genId);
    void llmCancelLoad();

    boolean llmUpdateTuning(
        int nThreads,
        int nThreadsBatch,
        int pollLevel,
        boolean pinGenCluster,
        boolean pinBatchCluster,
        boolean batchAllowLittle
    );

    boolean llmPredecodeSystemUtf8(in byte[] promptUtf8);
    boolean llmSaveChatState(String filePath, String modelFingerprint);
    boolean llmLoadChatState(String filePath, String modelFingerprint);
    byte[] llmModelInfoJsonUtf8();
    boolean llmLastPromptOpenedThink();
    float[] llmLastMetrics();
    byte[] llmLastErrorUtf8();
    int llmCountTokensUtf8(in byte[] textUtf8);

    byte[] llmFormatChatUtf8(
        in String[] roles,
        in String[] contents,
        boolean addAssistant,
        boolean enableThinking
    );

    float llmGenerateUtf8(
        long genId,
        in byte[] promptUtf8,
        in String[] imagePaths,
        in int[] imageMaxEdges,
        boolean enableThinking,
        int reasoningBudget,
        int maxTokens,
        float temp,
        float topP,
        int topK,
        float repeatPenalty,
        boolean enableSpecNgram,
        int systemKeepTokens,
        IEngineCallback callback
    );

    boolean sdLoad(
        String modelPath,
        String diffusionModelPath,
        String vaePath,
        String taesdPath,
        String clipLPath,
        String clipGPath,
        String t5xxlPath,
        String llmPath,
        int nThreads,
        boolean convDirect,
        boolean flashAttn,
        boolean enableMmap,
        int maxRamMb
    );

    void sdUnload();
    void sdCancel();
    byte[] sdArchUtf8();
    double sdLoadTimeMs();
    byte[] sdLastErrorUtf8();

    String sdGenerateToFile(
        String prompt,
        String negativePrompt,
        int width,
        int height,
        int steps,
        float cfgScale,
        String sampler,
        long seed,
        String outPngPath,
        IEngineCallback callback
    );

    long getEngineRssMb();
}

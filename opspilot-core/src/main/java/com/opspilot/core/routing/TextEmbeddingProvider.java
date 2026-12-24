package com.opspilot.core.routing;

import java.util.ArrayList;
import java.util.List;

/**
 * Generates dense vector embeddings for Tool RAG and semantic memory retrieval.
 * Supports single and batch embedding (implementations backed by remote/local APIs override embedBatch).
 */
public interface TextEmbeddingProvider {
    float[] embed(String text);

    default List<float[]> embedBatch(List<String> texts) {
        List<float[]> out = new ArrayList<>(texts.size());
        for (String t : texts) {
            out.add(embed(t));
        }
        return out;
    }

    default int nativeDimensions() {
        return LocalSemanticEmbeddingProvider.DIMENSIONS;
    }

    String providerName();
}

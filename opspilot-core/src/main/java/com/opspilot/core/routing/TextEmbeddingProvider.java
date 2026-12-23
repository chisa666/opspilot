package com.opspilot.core.routing;

/**
 * Generates dense vector embeddings for Tool RAG and semantic memory retrieval.
 */
public interface TextEmbeddingProvider {
    float[] embed(String text);

    String providerName();
}

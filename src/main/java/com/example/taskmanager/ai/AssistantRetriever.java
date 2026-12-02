package com.example.taskmanager.ai;

import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * Tenant- and owner-scoped similarity search over task embeddings ("personal" RAG retrieval):
 * tenant isolation comes from RLS (the search runs on the transaction's connection, whose tenant
 * {@code TenantTransactionManager} bound), and owner scoping from a metadata filter — together
 * matching the per-user visibility of the task API. The vector store is optional (absent when AI is disabled).
 */
@Component
public class AssistantRetriever {

    private final ObjectProvider<VectorStore> vectorStoreProvider;

    public AssistantRetriever(ObjectProvider<VectorStore> vectorStoreProvider) {
        this.vectorStoreProvider = vectorStoreProvider;
    }

    @Transactional
    public List<Document> retrieve(String question, String owner, int topK) {
        VectorStore vectorStore = vectorStoreProvider.getIfAvailable();
        if (vectorStore == null) {
            throw new IllegalStateException("Vector store is not configured");
        }
        var ownerFilter = new FilterExpressionBuilder().eq("owner", owner).build();
        return vectorStore.similaritySearch(SearchRequest.builder()
                .query(question)
                .topK(topK)
                .filterExpression(ownerFilter)
                .build());
    }
}

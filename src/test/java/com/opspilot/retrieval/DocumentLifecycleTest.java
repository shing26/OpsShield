package com.opspilot.retrieval;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** K1（ADR-0051）：生命周期只有一个判据；null（旧索引）按 active 处理。 */
class DocumentLifecycleTest {

    @Test
    void fieldNameAndStatesAreConstants() {
        assertEquals("metadata.doc_status", DocumentLifecycle.STATUS_FIELD);
        assertEquals("active", DocumentLifecycle.ACTIVE);
        assertEquals("archived", DocumentLifecycle.ARCHIVED);
    }

    @Test
    void nullAndActiveAreRetrievableArchivedIsNot() {
        assertTrue(DocumentLifecycle.isRetrievable(null), "旧索引缺字段必须仍可检索");
        assertTrue(DocumentLifecycle.isRetrievable(DocumentLifecycle.ACTIVE));
        assertFalse(DocumentLifecycle.isRetrievable(DocumentLifecycle.ARCHIVED));
    }
}

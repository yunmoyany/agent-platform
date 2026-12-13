-- =====================================================================
-- Agent Platform v2.2 Migration: Add reference_answer to ai_eval_case
-- =====================================================================

ALTER TABLE ai_eval_case
    ADD COLUMN reference_answer TEXT NULL COMMENT 'Ground-truth reference passage for corpus export' AFTER expected_doc_name;

-- Finds a member's history by any ID they have ever been merged with.
CREATE INDEX merge_audit_members ON merge_audit USING gin (member_ids);

-- Merges made before history was recorded.
INSERT INTO merge_audit (tenant_id, golden_id, member_ids, action, created_at)
SELECT tenant_id, golden_id, member_ids, 'merged', updated_at
FROM golden_members
WHERE cardinality(member_ids) > 1;

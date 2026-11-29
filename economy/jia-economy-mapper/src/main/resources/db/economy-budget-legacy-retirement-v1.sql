-- Explicit maintenance ONLY, after all old application/maintenance writers are stopped.
-- SQL statement separator is ;; (mysql client: DELIMITER ;; before SOURCE, restore afterwards).
-- Not wired to startup or schema-maintenance auto-install. Never use --force.
-- Nonempty source tables require a separately reviewed data/evidence migration; this script never deletes rows.
-- MySQL DDL is not transactional. Absent targets permit resumption, but all existing targets are checked first.
CREATE PROCEDURE cyf_retire_budget_legacy_v1()
SQL SECURITY INVOKER
BEGIN
    DECLARE occupied BOOLEAN DEFAULT FALSE;
    IF DATABASE() IS NULL THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='Select the explicitly authorized database first';
    END IF;
    IF EXISTS (SELECT 1 FROM information_schema.key_column_usage
        WHERE referenced_table_schema=DATABASE() AND referenced_table_name IN ('economy_history_feature_projection','economy_task_benchmark_use_projection','economy_task_benchmark_use_stop','economy_task_benchmark_use_grant','economy_task_estimator_current','economy_task_estimator_evidence')
        AND (table_schema<>DATABASE() OR table_name NOT IN ('economy_history_feature_projection','economy_task_benchmark_use_projection','economy_task_benchmark_use_stop','economy_task_benchmark_use_grant','economy_task_estimator_current','economy_task_estimator_evidence'))) THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='External foreign key references a retired budget table';
    END IF;
    IF EXISTS (SELECT 1 FROM information_schema.view_table_usage
        WHERE table_schema=DATABASE() AND table_name IN ('economy_history_feature_projection','economy_task_benchmark_use_projection','economy_task_benchmark_use_stop','economy_task_benchmark_use_grant','economy_task_estimator_current','economy_task_estimator_evidence')) THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='A view still references a retired budget table';
    END IF;
    IF EXISTS (SELECT 1 FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='economy_history_feature_projection') THEN
        SELECT EXISTS(SELECT 1 FROM `economy_history_feature_projection` LIMIT 1) INTO occupied;
        IF occupied THEN
            SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='Nonempty economy_history_feature_projection: preserve original evidence';
        END IF;
    END IF;
    IF EXISTS (SELECT 1 FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='economy_task_benchmark_use_projection') THEN
        SELECT EXISTS(SELECT 1 FROM `economy_task_benchmark_use_projection` LIMIT 1) INTO occupied;
        IF occupied THEN
            SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='Nonempty economy_task_benchmark_use_projection: preserve original evidence';
        END IF;
    END IF;
    IF EXISTS (SELECT 1 FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='economy_task_benchmark_use_stop') THEN
        SELECT EXISTS(SELECT 1 FROM `economy_task_benchmark_use_stop` LIMIT 1) INTO occupied;
        IF occupied THEN
            SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='Nonempty economy_task_benchmark_use_stop: preserve original evidence';
        END IF;
    END IF;
    IF EXISTS (SELECT 1 FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='economy_task_benchmark_use_grant') THEN
        SELECT EXISTS(SELECT 1 FROM `economy_task_benchmark_use_grant` LIMIT 1) INTO occupied;
        IF occupied THEN
            SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='Nonempty economy_task_benchmark_use_grant: preserve original evidence';
        END IF;
    END IF;
    IF EXISTS (SELECT 1 FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='economy_task_estimator_current') THEN
        SELECT EXISTS(SELECT 1 FROM `economy_task_estimator_current` LIMIT 1) INTO occupied;
        IF occupied THEN
            SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='Nonempty economy_task_estimator_current: preserve original evidence';
        END IF;
    END IF;
    IF EXISTS (SELECT 1 FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='economy_task_estimator_evidence') THEN
        SELECT EXISTS(SELECT 1 FROM `economy_task_estimator_evidence` LIMIT 1) INTO occupied;
        IF occupied THEN
            SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='Nonempty economy_task_estimator_evidence: preserve original evidence';
        END IF;
    END IF;
    DROP TABLE IF EXISTS `economy_history_feature_projection`,
        `economy_task_benchmark_use_projection`,
        `economy_task_benchmark_use_stop`,
        `economy_task_benchmark_use_grant`,
        `economy_task_estimator_current`,
        `economy_task_estimator_evidence`;
END;;
CALL cyf_retire_budget_legacy_v1();;
DROP PROCEDURE cyf_retire_budget_legacy_v1;;

-- Story 9.9: the limits, thresholds and spending ceiling that an administrator changed, one row per changed setting. A
-- setting without a row has its start-up value (GMSHIELD_LIMIT_*, GMSHIELD_BLOCK_*; the ceiling: none). value is in the
-- setting's whole unit: bytes, a count, seconds or US dollar cents; null only for no ceiling. version counts the changes.
--
-- Rolling back the backend past this script needs nothing to run: the earlier release neither reads nor writes the table
-- and uses the start-up values. The rows apply again when a release that reads them runs.
-- To undo the script itself: drop table setting;
create table setting (
    name    text   primary key check (name ~ '^[a-z][a-z_]{0,39}$'),
    value   bigint check (value >= 0),
    version bigint not null check (version > 0),
    check (value is not null or name = 'spending_ceiling')
);

/**
 * The limits module's stores: {@code model_call_usage} (Story 2.4), one row per model call keyed by the worker's call id,
 * written once ({@code ON CONFLICT DO NOTHING}) in the caller's transaction; from Story 9.2 the cost of each call, its
 * monthly totals ({@code account_month_cost}, {@code installation_month_cost}) and the prices ({@code model_price}, whose
 * rows are only added); from Story 9.3 the questions per day and the pages per version that the limits count
 * ({@code account_day_questions}, {@code version_pages}) and an account's lock row ({@code account_usage_lock}). Through {@code JdbcClient}.
 * From Story 9.4 the request rates in Redis ({@code gmshield:limit:rate:}), through Bucket4j. Ids, words and numbers only.
 */
package io.github.gmshield.limits.data;

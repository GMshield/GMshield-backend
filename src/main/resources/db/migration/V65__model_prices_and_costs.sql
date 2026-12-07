-- Story 9.2: the price of each model, the cost of each model call, and monthly totals.
-- model_price holds whole nano-dollars (a billionth of a US dollar) per token, so 1 USD per million tokens is 1000.
-- The row in force is the latest whose starts_on (a UTC day) is not in the future. Rows are only added: the revoke takes
-- the application's own rights to change or remove one, as V64 does for audit_entry. Inserting and reading stay.
-- The seed is the Azure retail price list (Global Standard, Brazil South), read 2026-12-03.
-- A call's cost and both totals change in the transaction that stores the usage. month is the first day of a UTC month.
-- The totals of an account go with it; the installation's hold no account and stay.
-- The calls stored before this script are priced at the seeded price and totalled in the month they were made. A call
-- whose model has no price keeps a null cost and is in no total.
--
-- Rolling back the backend past this script needs nothing to run: cost_nanos is nullable, so the earlier release keeps
-- inserting. Its calls have no cost and are in no total. It also leaves the totals of an account it deletes; once the
-- backend is on this release again: delete from account_month_cost where owner_id not in (select id from account);
-- To undo the script itself: drop table installation_month_cost, account_month_cost, model_price;
-- alter table model_call_usage drop column cost_nanos;
create table model_price (
    provider          varchar(32)  not null,
    model             varchar(128) not null,
    starts_on         date         not null,
    input_nanos       bigint       not null check (input_nanos >= 0),
    cache_read_nanos  bigint       not null check (cache_read_nanos >= 0),
    cache_write_nanos bigint       not null check (cache_write_nanos >= 0),
    output_nanos      bigint       not null check (output_nanos >= 0),
    constraint model_price_pkey primary key (provider, model, starts_on)
);

insert into model_price (provider, model, starts_on, input_nanos, cache_read_nanos, cache_write_nanos, output_nanos)
values ('azure-openai', 'gpt-6.1-terra', date '2026-10-01', 1000, 50, 1250, 5000),
       ('azure-openai', 'gpt-6-luna', date '2026-10-01', 100, 10, 125, 500);

revoke update, delete, truncate on model_price from current_user;

alter table model_call_usage add column cost_nanos bigint
    constraint model_call_usage_cost_check check (cost_nanos >= 0);

create table account_month_cost (
    owner_id   uuid   not null,
    month      date   not null check (extract(day from month) = 1),
    cost_nanos bigint not null check (cost_nanos >= 0),
    constraint account_month_cost_pkey primary key (owner_id, month)
);

create table installation_month_cost (
    month      date   not null check (extract(day from month) = 1),
    cost_nanos bigint not null check (cost_nanos >= 0),
    constraint installation_month_cost_pkey primary key (month)
);

update model_call_usage u
set cost_nanos = greatest(u.input_tokens - u.cache_read - u.cache_write, 0) * p.input_nanos
    + u.cache_read * p.cache_read_nanos + u.cache_write * p.cache_write_nanos + u.output_tokens * p.output_nanos
from model_price p
where p.provider = u.provider and p.model = u.model;

insert into account_month_cost (owner_id, month, cost_nanos)
select owner_id, date_trunc('month', created_at at time zone 'UTC')::date, sum(cost_nanos)
from model_call_usage
where cost_nanos is not null
group by 1, 2;

insert into installation_month_cost (month, cost_nanos)
select month, sum(cost_nanos) from account_month_cost group by month;

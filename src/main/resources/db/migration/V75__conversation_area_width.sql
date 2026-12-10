-- conversation.area was varchar(16) (V30), and 'character-creation', one of the areas V74 allows, has 18 characters:
-- PostgreSQL refused every conversation of that area ("value too long for type character varying(16)"), so asking in
-- Criação de Personagens failed. The column now holds 32 characters, room for every area and for a longer word later.
-- A wider varchar changes neither the rows nor the index on (owner_id, campaign_id, area, last_asked_at): PostgreSQL
-- only records the new limit. V74's check on the six words stays as it is.
-- The previous backend release reads and writes the wider column unchanged. Rolling back past V75, with the backend
-- stopped: first move the conversations of the new areas as V74's header says (no 'character-creation' row may stay,
-- or narrowing fails), then give the column its 16 characters back (the same statement as below, with 16).
-- Structure only: no trigger, procedure or row-level security.
alter table conversation
    alter column area type varchar(32);

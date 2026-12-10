-- The creation assistants (2026-12-10): four more conversation areas. A conversation's area is now questions
-- (Consultas), rules (Criação de Regras), stories (Criação de Histórias), character-creation (Criação de Personagens), monsters
-- (Criação de Monstros) or encounters (Criação de Encontros). The check on conversation.area (V30) is replaced by one
-- that also allows the four new words; no row changes.
-- The previous backend release writes only 'questions' and 'rules', which the new check still allows, so it keeps
-- working on this schema. It does not know the new areas: rolling back past V74 once such conversations exist, with the
-- backend stopped, first move them to an area that release knows (update conversation set area = 'questions' where
-- area in ('stories', 'character-creation', 'monsters', 'encounters')), then restore V30's check.
-- The same release adds the job kind 'conversation.turn' (a turn whose kind the worker decides; no schema change:
-- turn.kind still holds 'question' or 'draft'). The previous release has no handler for it: before rolling back, cancel
-- every job of kind 'conversation.turn' that has not ended (state waiting, offered or running), as V47 says of
-- 'content.draft'. Structure only: no trigger, procedure or row-level security.
alter table conversation
    drop constraint conversation_area_check,
    add constraint conversation_area_check
        check (area in ('questions', 'rules', 'stories', 'character-creation', 'monsters', 'encounters'));

-- ADT-235: remember the web login's username on the link code so the in-game
-- preview can show which login a code belongs to. Nullable and not backfilled:
-- codes created before this column existed simply have no username, and they
-- expire within minutes.
ALTER TABLE explorer_link_code
    ADD COLUMN web_username VARCHAR(255) NULL AFTER minecraft_name;

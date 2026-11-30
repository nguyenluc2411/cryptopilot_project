-- OBS-5 (Report 5 Round 2): the "edited" label of a post or comment was read from updated_at, which every row change
-- moves, so a post an administrator hid and then restored showed as edited. edited_at is written only when the author
-- saves an edit (UC-29 post, UC-31 comment); moderation keeps moving updated_at and leaves edited_at alone.
--
-- Existing rows stay NULL: updated_at cannot tell an edit from a moderation change, so a past edit loses its label
-- rather than a moderated row gaining a false one.
--
-- Data quality refactoring: Ambler, S. & Sadalage, P. (2006). Refactoring Databases, ch. 5. Earlier migrations are not
-- edited.

ALTER TABLE forum_post
    ADD COLUMN edited_at timestamptz;

ALTER TABLE forum_comment
    ADD COLUMN edited_at timestamptz;

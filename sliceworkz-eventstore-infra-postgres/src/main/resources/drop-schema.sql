--
-- Sliceworkz Eventstore - a Java/Postgres DCB Eventstore implementation
-- Copyright © 2025-2026 Sliceworkz / XTi (info@sliceworkz.org)
--
-- This program is free software: you can redistribute it and/or modify
-- it under the terms of the GNU Lesser General Public License as published by
-- the Free Software Foundation, either version 3 of the License, or
-- (at your option) any later version.
--
-- This program is distributed in the hope that it will be useful,
-- but WITHOUT ANY WARRANTY; without even the implied warranty of
-- MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
-- GNU Lesser General Public License for more details.
--
-- You should have received a copy of the GNU Lesser General Public License
-- along with this program.  If not, see <http://www.gnu.org/licenses/>.
--

----
---- __NOTICE__
----
---- Eventstore database schema DROP script
----
----
---- "PREFIX" can be removed or replaced to allow multiple eventstores next to each other in one database schema
----

DROP TABLE IF EXISTS PREFIX_bookmarks CASCADE;
DROP TABLE IF EXISTS PREFIX_events CASCADE;

-- The triggers go with the tables above (CASCADE), but the functions are schema-level objects and do
-- not. Dropping them is what makes RECREATE mean what it says: without this, a function body from an
-- older release survived the "drop and recreate from scratch" mode and the freshly created trigger was
-- wired straight back to it.
DROP FUNCTION IF EXISTS PREFIX_notify_event_appended() CASCADE;
DROP FUNCTION IF EXISTS PREFIX_notify_bookmark_placed() CASCADE;

DROP TABLE IF EXISTS PREFIX_leases CASCADE;
DROP TABLE IF EXISTS PREFIX_lease_contenders CASCADE;

DROP TABLE IF EXISTS PREFIX_shredding_keys CASCADE;
DROP TABLE IF EXISTS PREFIX_detached_values CASCADE;

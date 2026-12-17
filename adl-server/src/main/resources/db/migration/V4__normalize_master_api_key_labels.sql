-- SPDX-FileCopyrightText: 2026 Deutsche Telekom AG and others
--
-- SPDX-License-Identifier: Apache-2.0

UPDATE organization_api_keys
SET label = 'initial'
WHERE label COLLATE "C" = 'master' COLLATE "C";

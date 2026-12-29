@core @sync
Feature: Remote synchronization safe behavior
  Local workspaces synchronize safely with a remote WebDAV server without silently deleting
  user files or overwriting concurrent remote edits.

  Background:
    Given an empty workspace
    And a configured local remote sync server

  Scenario: First sync publishes local memos without emitting remote deletes
    Given the remote server has document "2026_11_01.md" with content "## 09:00:00\n\nremote memo\n"
    When I create a memo "local synced thought"
    And I sync with the remote server
    Then the sync emits no remote deletes
    And the remote server contains the synced workspace markdown

  Scenario: Concurrent local and remote edits open a conflict instead of overwriting either side
    When I create a memo "shared baseline note"
    And I sync with the remote server
    Then the sync advances the durable baseline
    When I edit the memo "shared baseline note" to "local conflicting edit"
    And the remote server overwrites the synced document with "## 12:00:00\n\nremote conflicting edit\n"
    And I sync with the remote server
    Then the sync reports an open conflict
    And the sync emits no remote deletes

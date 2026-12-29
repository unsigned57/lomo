@core @sync
Feature: Preserve local and remote edits through synchronization failures

  Background:
    Given an empty workspace
    And a configured local remote sync server

  Scenario: A failed sync leaves a durable edit available to publish on retry
    When I create a memo "before disconnection"
    And I sync with the remote server
    And I edit the memo "before disconnection" to "written while offline"
    And the remote server becomes unavailable
    And I try to sync with the remote server
    Then the sync reports a connection failure
    When I reopen the workspace
    Then the memo "written while offline" is visible
    And the workspace markdown contains "written while offline"
    When the remote server becomes available
    And I sync with the remote server
    Then the remote server contains the synced workspace document with "written while offline"
    And the sync emits no remote deletes

  Scenario: Conflicting edits survive on their respective sides after a restart
    When I create a memo "shared first draft"
    And I sync with the remote server
    And I edit the memo "shared first draft" to "keep this local edit"
    And the remote server overwrites the synced document with "- 12:00:00 keep this remote edit\n"
    And I sync with the remote server
    Then the sync reports an open conflict
    When I reopen the workspace
    Then the memo "keep this local edit" is visible
    And the workspace markdown contains "keep this local edit"
    And the remote server contains the synced workspace document with "keep this remote edit"

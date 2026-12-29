@core @sync
Feature: Remote synchronization pull and steady-state convergence

  Scenario: Remote changes pull into the local workspace and steady-state re-sync stays clean
    Given an empty workspace
    And a configured local remote sync server
    And the remote server has document "2026_11_02.md" with content "## 10:15:00\n\nremote peer note\n"
    When I create a memo "local initial note"
    And I sync with the remote server
    Then the sync emits no remote deletes
    And the remote server contains the synced workspace document with "local initial note"
    And the sync baseline advances
    When I sync with the remote server
    Then the sync opens no conflicts
    And the sync emits no remote deletes

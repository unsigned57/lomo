@core @archive
Feature: Restore and reopen a workspace from a backup

  Scenario: A legacy v2 ZIP replaces the active notes and restores its original files
    Given an empty workspace
    When I create a memo "note from the previous workspace"
    And I restore the legacy v2 ZIP backup
    And I reopen the workspace
    Then the workspace markdown contains "archive seed #t"
    And the workspace markdown contains "imported memo body #archive"
    And the memo "note from the previous workspace" is not visible
    And the restored attachment "media/shot.png" matches the original

  Scenario: A damaged backup cannot displace live notes
    Given an empty workspace
    When I create a memo "keep my live note"
    And I try to restore a damaged backup
    Then the backup is rejected as corrupt
    When I reopen the workspace
    Then the memo "keep my live note" is visible
    And the workspace markdown contains "keep my live note"

  Scenario: A full backup restores both the task and pin after another restart
    Given an empty workspace
    When I create a memo "- [x] Complete packing"
    And I pin the memo "Complete packing"
    And I export a full archive backup and restore it into a fresh workspace
    And I reopen the workspace
    Then the memo "Complete packing" is pinned
    And the task "Complete packing" is completed
    And the workspace markdown contains "- [x] Complete packing"

  Scenario: Edits following a v2 restore go into the restored workspace
    Given an empty workspace
    When I create a memo "earlier generation"
    And I restore the legacy v2 ZIP backup
    Then the memo "earlier generation" is not visible
    When I create a memo "first new note after import"
    Then the workspace markdown contains "first new note after import"
    And the workspace markdown contains "archive seed #t"
    When I reopen the workspace
    Then the memo "first new note after import" is visible
    And the memo "earlier generation" is not visible

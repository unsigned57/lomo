@core @sync
Feature: Publication and recovery over the supported HTTP providers

  Scenario Outline: An unlanded remote file stays available for the next pull after a restart
    Given an empty workspace
    And a configured local "<provider>" sync server
    And the remote server has document "1999_06_17.md" with content "- 09:00:00 remote journal\n"
    When I create a memo "local journal #travel"
    And I sync with the remote server
    Then the sync schedules one incoming document
    And the remote document "1999_06_17.md" contains "remote journal"
    And the remote server contains the synced workspace markdown
    And the sync emits no remote deletes
    When I reopen the workspace
    Then "1999_06_17.md" is absent from the durable sync baseline
    When I sync with the remote server
    Then the sync schedules one incoming document
    And the sync opens no conflicts
    And the sync emits no remote deletes
    And the remote document "1999_06_17.md" contains "remote journal"
    And the memo "local journal #travel" is visible

    Examples:
      | provider |
      | WebDAV   |
      | S3       |

  Scenario Outline: Losing connectivity does not discard either side of a concurrent edit
    Given an empty workspace
    And a configured local "<provider>" sync server
    When I create a memo "original journal"
    And I sync with the remote server
    And the remote server overwrites the synced document with "- 09:00:00 edited by peer\n"
    And the remote server becomes unavailable
    And I edit the memo "original journal" to "written offline"
    And I try to sync with the remote server
    Then the sync reports a connection failure
    When I reopen the workspace
    And the remote server becomes available
    And I sync with the remote server
    Then the sync reports an open conflict
    And the sync emits no remote deletes
    When I reopen the workspace
    Then the conflict is still open
    And the remote server contains the synced workspace document with "edited by peer"
    And the memo "written offline" is visible
    And the workspace markdown contains "written offline"

    Examples:
      | provider |
      | WebDAV   |
      | S3       |

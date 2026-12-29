@core @lan
Feature: Receiving a memo from a nearby device

  Background:
    Given an empty workspace
    And a nearby device offers the memo "Meet by the river 河边 #weekend"

  Scenario: A lost acknowledgement and repeated delivery never duplicate an approved memo
    When I approve the nearby share
    And the shared memo is saved but the acknowledgement is interrupted
    And I reopen the workspace
    And I save the shared memo
    And I reopen the workspace
    And I save the shared memo
    Then the memo list shows:
      | Meet by the river 河边 #weekend |
    And the workspace markdown contains "Meet by the river 河边 #weekend"

  Scenario: Declining a share survives a restart
    When I decline the nearby share
    And I reopen the workspace
    And I try to save the shared memo after 1 minute
    Then the share is refused because "no approval was granted"
    And the memo list is empty

  Scenario: An old approval cannot be used to add a note later
    When I approve the nearby share
    And I reopen the workspace
    And I try to save the shared memo after 16 minutes
    Then the share is refused because "approval expired"
    And the memo list is empty

  Scenario: An approval does not follow the user into a restored workspace
    When I create a memo "Ready to back up"
    And I approve the nearby share
    And I export a full archive backup and restore it into a fresh workspace
    And I try to save the shared memo after 1 minute
    Then the share is refused because "the workspace changed"
    When I reopen the workspace
    Then the memo list shows:
      | Ready to back up |

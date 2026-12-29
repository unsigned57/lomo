@core @archive
Feature: Archive backup and restore
  Exported full-volume archives preserve memos, task states, and pin metadata when restored
  into a fresh workspace.

  Background:
    Given an empty workspace

  Scenario: Full volume backup restores memos and pin state into a clean workspace
    When I create a memo "archived knowledge #backup"
    And I pin the memo "archived knowledge #backup"
    And I create a memo "- [ ] verify archive restore"
    And I toggle the task "verify archive restore"
    And I export a full archive backup and restore it into a fresh workspace
    Then the memo "archived knowledge #backup" is visible
    And the memo "archived knowledge #backup" is pinned
    And the task "verify archive restore" is completed

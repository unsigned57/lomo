@core @tui @android @memo
Feature: Round trips through the editor and task list

  Scenario: Mixed language text and emoji survive a restart without losing adjacent characters
    Given an empty workspace
    When I create a memo "旅行 🏔️ travel 🌿 #trip"
    And I reopen the workspace
    Then the memo "旅行 🏔️ travel 🌿" is visible
    And the workspace markdown contains "旅行 🏔️ travel 🌿 #trip"

  Scenario: Reopening a completed task restores an unchecked box in the note and on disk
    Given an empty workspace
    When I create a memo "- [x] Check the map"
    Then the task "Check the map" is completed
    When I toggle the task "Check the map"
    And I reopen the workspace
    Then the task "Check the map" is open
    And the workspace markdown contains "- [ ] Check the map"

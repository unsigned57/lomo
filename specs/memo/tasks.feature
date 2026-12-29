@core @tui @android @memo
Feature: Markdown task toggling
  Users can toggle checkbox tasks and rely on durable Markdown persistence across reopen.

  Background:
    Given an empty workspace

  Scenario: Toggling a task updates both the task projection and Markdown on disk
    When I create a memo "- [ ] Ship behavior test harness"
    Then the task "Ship behavior test harness" is open
    When I toggle the task "Ship behavior test harness"
    And I reopen the workspace
    Then the task "Ship behavior test harness" is completed
    And the workspace markdown contains "- [x] Ship behavior test harness"

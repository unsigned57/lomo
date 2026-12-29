@tui @android @memo
Feature: Authorized empty workspace persistence

  Scenario: An empty authorized workspace survives process restart without re-prompting setup
    Given an empty workspace
    When I reopen the workspace
    Then the memo list is empty

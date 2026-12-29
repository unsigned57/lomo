@core @tui @android @memo
Feature: Memo lifecycle
  Users can create, edit, pin, and persist memos across workspace reopens.

  Background:
    Given an empty workspace

  Scenario: Create and persist a memo with CJK and tag content
    When I create a memo "第一条想法 #lomo"
    And I reopen the workspace
    Then the memo "第一条想法 #lomo" is visible
    And the workspace markdown contains "第一条想法 #lomo"

  Scenario: Edit an existing memo and preserve the updated text after reopen
    When I create a memo "initial draft"
    And I edit the memo "initial draft" to "revised final note"
    And I reopen the workspace
    Then the memo "revised final note" is visible
    And the memo "initial draft" is not visible

  Scenario: Pinning a memo survives workspace reopen
    When I create a memo "ordinary memo"
    And I create a memo "important reminder"
    And I pin the memo "important reminder"
    And I reopen the workspace
    Then the memo "important reminder" is pinned

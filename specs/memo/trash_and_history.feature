@core @tui @android @memo
Feature: Trash and recovery
  Deleted memos move to trash, can be restored back to active notes, or permanently emptied.

  Background:
    Given an empty workspace

  Scenario: Delete a memo to trash and restore it back into the active list
    When I create a memo "recoverable thought"
    And I delete the memo "recoverable thought"
    Then the memo "recoverable thought" is not visible
    And the memo "recoverable thought" is in trash
    When I restore the memo "recoverable thought" from trash
    And I reopen the workspace
    Then the memo "recoverable thought" is visible
    And the trash is empty

  Scenario: Emptying trash permanently removes trashed memos
    When I create a memo "disposable note"
    And I delete the memo "disposable note"
    And I empty the trash
    And I reopen the workspace
    Then the memo "disposable note" is not visible
    And the trash is empty

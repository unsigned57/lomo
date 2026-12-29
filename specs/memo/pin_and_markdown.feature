@core @tui @android @memo
Feature: Pin toggling and structured Markdown persistence

  Scenario: Unpinning a memo clears its pinned state and coexists with Markdown task notes
    Given an empty workspace
    When I create a memo "pinned reference header"
    And I pin the memo "pinned reference header"
    And I create a memo "- [ ] follow up markdown note"
    Then the memo "pinned reference header" is pinned
    And the memo "follow up markdown note" is visible
    When I unpin the memo "pinned reference header"
    And I reopen the workspace
    Then the memo "pinned reference header" is not pinned
    And the memo "follow up markdown note" is visible

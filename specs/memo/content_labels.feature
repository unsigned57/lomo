@core @tui @android @memo @labels
Feature: Distinguishing memo text from controls

  Scenario: Words from the interface in a note do not change the visible list or its pins
    Given a workspace containing memos:
      | Pinned is just a word   |
      | Write a thought today   |
    Then the memo list shows:
      | Pinned is just a word   |
      | Write a thought today   |
    And the memo "Pinned is just a word" is not pinned
    When I pin the memo "Write a thought today"
    And I reopen the workspace
    Then the memo "Write a thought today" is pinned
    And the memo "Pinned is just a word" is not pinned

  Scenario: Only the selected task changes in a note with two checkboxes
    Given an empty workspace
    When I create a multiline memo:
      """
      - [ ] Buy fresh bread
      - [ ] Call the florist
      """
    And I toggle the task "Call the florist"
    And I reopen the workspace
    Then the task "Buy fresh bread" is open
    And the task "Call the florist" is completed
    And the workspace markdown contains "- [ ] Buy fresh bread"
    And the workspace markdown contains "- [x] Call the florist"

@core @tui @android @memo
Feature: Memo tag filtering

  Scenario: Filtering by a tag shows only matching memos and clearing restores all memos
    Given a workspace containing memos:
      | Release checklist #work    |
      | Weekend hike plan #outdoor |
    When I filter memos by tag "work"
    Then the memo "Release checklist" is visible
    And the memo "Weekend hike plan" is not visible
    When I clear the tag filter
    Then the memo list shows:
      | Release checklist #work    |
      | Weekend hike plan #outdoor |

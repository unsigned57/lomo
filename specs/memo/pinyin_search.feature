@core @android @memo
Feature: Fuzzy Pinyin search

  Scenario: Fuzzy search matches Chinese memos by Pinyin initials while excluding non-matches
    Given a workspace containing memos:
      | 八达岭长城游记 #travel |
      | Weekend grocery list #home |
    When I fuzzy search for "bdlcc"
    Then the memo "八达岭长城游记" is visible
    And the memo "Weekend grocery list" is not visible
    When I clear the search
    Then the memo list shows:
      | 八达岭长城游记 #travel |
      | Weekend grocery list #home |

@core @memo @search
Feature: Prefix search after changing a large collection of labels

  Scenario: A broad prefix returns every matching note once as labels change
    Given a workspace containing memos:
      | Archive register |
      | Quiet hillside   |
      | Quasar           |
      | Zebra crossing   |
    When I search for "qu"
    Then the memo list shows:
      | Quiet hillside |
      | Quasar         |
    When I label the memo "Archive register" with 300 numbered tags starting with "quartz"
    And I search for "q"
    Then the memo list shows:
      | Archive register |
      | Quiet hillside   |
      | Quasar           |
    When I search for "quartz299"
    Then the memo list shows:
      | Archive register |
    When I edit the memo "Archive register" to "Unlabelled index"
    And I reopen the workspace
    And I search for "qu"
    Then the memo list shows:
      | Quiet hillside |
      | Quasar         |

  Scenario: Short Chinese and Pinyin prefixes find the same memo after restart
    Given a workspace containing memos:
      | 八达岭长城游记 |
      | Grocery list   |
    When I search for "八"
    Then the memo list shows:
      | 八达岭长城游记 |
    When I reopen the workspace
    And I fuzzy search for "bd"
    Then the memo list shows:
      | 八达岭长城游记 |

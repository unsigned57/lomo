@android @memo @table @reading @adaptive
Feature: Reading a Markdown table

  Scenario: Header and data cells remain readable after reopening a table with mixed alignment
    Given an empty workspace
    When I create a multiline memo:
      """
      | Item | Day | Qty |
      | :--- | :-: | --: |
      | Bread | Mon | 18 |
      | 梨子 | Tue | 32 |
      """
    And I reopen the workspace
    Then the screen shows "Item"
    And the screen shows "Day"
    And the screen shows "Qty"
    And the screen shows "Bread"
    And the screen shows "Mon"
    And the screen shows "梨子"
    And the screen shows "Tue"
    And the workspace markdown contains "| 梨子 | Tue | 32 |"

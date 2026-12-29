@core @android @memo
Feature: Memo version history restoration

  Scenario: Restoring an earlier revision reverts the memo and remains editable after trash recovery
    Given an empty workspace
    When I create a memo "rollback original note"
    And I edit the memo "rollback original note" to "temporary edited note"
    And I restore the previous revision of memo "temporary edited note"
    Then the memo "rollback original note" is visible
    And the memo "temporary edited note" is not visible
    When I delete the memo "rollback original note"
    And I restore the memo "rollback original note" from trash
    And I edit the memo "rollback original note" to "recovered final note"
    And I reopen the workspace
    Then the memo "recovered final note" is visible
    And the memo "rollback original note" is not visible
    And the memo "temporary edited note" is not visible

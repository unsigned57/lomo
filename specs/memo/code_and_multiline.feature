@core @tui @android @memo
Feature: Multiline and fenced code block memos

  Scenario: A fenced code block memo stays visible and persists across workspace reopen
    Given an empty workspace
    When I create a multiline memo:
      """
      ```text
      code-preview-line-01
      code-preview-line-02
      ```
      """
    And I reopen the workspace
    Then the memo "code-preview-line-01" is visible
    And the workspace markdown contains "code-preview-line-02"

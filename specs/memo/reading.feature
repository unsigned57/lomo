@android @memo @reading
Feature: Expanding and collapsing a long memo

  Background:
    Given an empty workspace

  Scenario: The end of a multi-paragraph note can be reached and hidden again
    When I create a multiline memo:
      """
      Before breakfast

      First observation

      Second observation

      Third observation

      Fourth observation

      Fifth observation

      Sixth observation

      Seventh observation

      Eighth observation

      Ninth observation

      Tenth observation

      Eleventh observation

      After dinner
      """
    Then the screen shows "Expand"
    And the screen hides "After dinner"
    When I choose "Expand"
    And I scroll to "After dinner"
    Then the screen shows "After dinner"
    When I choose "Collapse"
    Then the screen shows "Expand"
    And the screen hides "After dinner"
    And the workspace markdown contains "After dinner"

  Scenario: A fenced code block keeps the final line available after expansion
    When I create a multiline memo:
      """
      ```text
      first instruction
      line 02
      line 03
      line 04
      line 05
      line 06
      line 07
      line 08
      line 09
      line 10
      line 11
      line 12
      line 13
      line 14
      line 15
      final instruction
      ```
      """
    Then the memo "first instruction" is visible
    When I choose "Expand"
    And I scroll to "Collapse"
    Then the screen shows "final instruction"
    When I choose "Collapse"
    Then the screen shows "Expand"

  @regression
  Scenario: A short note with many line breaks expands when its text is tapped
    When I create a multiline memo:
      """
      Walking route
      Start
      Bridge
      Crossroads
      Old town
      Orchard
      Market
      Museum
      Windmill
      Garden
      Lookout
      Lake
      Final stop
      """
    Then the screen shows "Expand"
    When I tap the text of the memo "Walking route"
    Then the screen shows "Collapse"
    And the screen shows "Final stop"
    And the workspace markdown contains "Final stop"

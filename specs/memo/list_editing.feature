@android @memo @editor @list_editing
Feature: Continuing a numbered list while typing
  Each quoted line includes the spaces a writer expects to keep.

  Background:
    Given an empty workspace

  Scenario: An inserted list item and its renumbered siblings undo and redo together
    When I start a draft with these lines:
      | "1. first"  |
      | "2. second" |
      | "3. third"  |
    And I press Enter at the end of draft line 1
    Then the draft has exactly these lines:
      | "1. first"  |
      | "2. "       |
      | "3. second" |
      | "4. third"  |
    When I choose "Undo"
    Then the draft has exactly these lines:
      | "1. first"  |
      | "2. second" |
      | "3. third"  |
    When I choose "Redo"
    Then the draft has exactly these lines:
      | "1. first"  |
      | "2. "       |
      | "3. second" |
      | "4. third"  |
    When I type "middle" at the cursor
    Then the draft has exactly these lines:
      | "1. first"  |
      | "2. middle" |
      | "3. second" |
      | "4. third"  |

  Scenario: Enter continues the current list without renumbering children or later lists
    When I start a draft with these lines:
      | "9. first"     |
      | "10. second"   |
      | "    1. child" |
      | "11. third"    |
      | ""             |
      | "outside"      |
      | ""             |
      | "1. separate"  |
    And I press Enter at the end of draft line 1
    Then the draft has exactly these lines:
      | "9. first"     |
      | "10. "         |
      | "11. second"   |
      | "    1. child" |
      | "12. third"    |
      | ""             |
      | "outside"      |
      | ""             |
      | "1. separate"  |
    When I type "middle" at the cursor
    Then the draft has exactly these lines:
      | "9. first"     |
      | "10. middle"   |
      | "11. second"   |
      | "    1. child" |
      | "12. third"    |
      | ""             |
      | "outside"      |
      | ""             |
      | "1. separate"  |

  Scenario: Enter after a numbered line inside a fenced code block leaves a plain blank line
    When I start a draft with these lines:
      | "```"        |
      | "1. literal" |
    And I press Enter at the end of draft line 2
    Then the draft has exactly these lines:
      | "```"        |
      | "1. literal" |
      | ""           |
    When I type "more" at the cursor
    Then the draft has exactly these lines:
      | "```"        |
      | "1. literal" |
      | "more"       |

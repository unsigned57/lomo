@android @memo @editor
Feature: Editing and previewing a draft before publication

  Background:
    Given an empty workspace

  Scenario: Changing editor size and preview mode preserves the exact draft
    When I start a draft "Morning notes 早上好"
    And I choose "Expand editor"
    And I choose "Collapse editor"
    And I choose "Expand editor"
    And I choose "Preview"
    Then the screen shows "Morning notes 早上好"
    When I choose "Collapse editor"
    Then the draft reads "Morning notes 早上好"
    When I choose "Save draft"
    Then the memo "Morning notes 早上好" is visible

  Scenario: Underline can be undone and redone without leaking markup into the preview
    When I start a draft ""
    And I choose "Expand editor"
    And I choose "Underline"
    Then the draft reads "<u></u>"
    When I choose "Undo"
    Then the draft reads ""
    When I choose "Redo"
    And I type "underlined" at the cursor
    Then the draft reads "<u>underlined</u>"
    When I choose "Preview"
    Then the screen shows "underlined"
    And the screen hides "<u>underlined</u>"
    When I choose "Collapse editor"
    And I choose "Save draft"
    Then the memo "underlined" is visible
    And the workspace markdown contains "<u>underlined</u>"

  @adaptive
  Scenario: Backfill time and reminder badges can be removed independently
    When I start a draft "Calendar appointment"
    And I choose "Backfill Memo"
    Then the screen shows "Backfill memo time"
    When I choose "Next"
    And I choose "Next"
    Then the screen shows "Seconds"
    When I choose "Use time"
    Then the screen shows "Backfill badge"
    When I choose "Add reminder"
    And I choose "Next"
    And I choose "Next"
    Then the screen shows "Repeat count"
    When I choose "Confirm"
    Then the screen shows "Reminder badge"
    When I choose "Backfill badge"
    Then the screen hides "Backfill badge"
    And the screen shows "Reminder badge"
    When I choose "Reminder badge"
    Then the screen hides "Reminder badge"
    And the draft reads "Calendar appointment"
    When I choose "Undo"
    Then the screen shows "Reminder badge"
    When I choose "Redo"
    Then the screen hides "Reminder badge"
    When I choose "Save draft"
    Then the memo "Calendar appointment" is visible

  Scenario: A quoted memo links back to the new thought
    When I create a memo "Morning run"
    And I quote the memo "Morning run"
    Then the screen shows "Morning run"
    When I type "Start with two miles" at the cursor
    And I choose "Save draft"
    Then the memo "Start with two miles" is visible
    When I choose "1 backlink"
    Then the screen shows "Start with two miles"
    When I choose "Start with two miles"
    Then the memo "Morning run" is visible

  Scenario: Both mention forms offer the same reference and preserve the query on full search
    When I create a memo "Morning Riverstone"
    And I start a draft "See @Riverstone"
    Then the screen shows "Matching notes"
    And the screen shows "Reference search"
    And the screen shows "Riverstone"
    And the screen shows "Reference results"
    When I choose "Morning Riverstone"
    And I replace the draft with "See [[Riverstone"
    Then the screen shows "Matching notes"
    When I choose "Morning Riverstone"
    Then the screen hides "Matching notes"
    When I choose "Save draft"
    Then the memo "See" is visible

  @reminder @regression
  Scenario: Removing a reminder preserves the words typed after adding it
    When I start a draft "Library visit"
    And I choose "Add reminder"
    And I choose "Next"
    And I choose "Next"
    And I choose "Confirm"
    Then the screen shows "Reminder badge"
    When I type " tomorrow" at the cursor
    Then the screen shows "Reminder badge"
    When I choose "Reminder badge"
    Then the screen hides "Reminder badge"
    And the draft reads "Library visit tomorrow"
    When I choose "Undo"
    Then the screen shows "Reminder badge"
    When I choose "Redo"
    Then the screen hides "Reminder badge"
    And the draft reads "Library visit tomorrow"
    When I choose "Save draft"
    And I reopen the workspace
    Then the memo "Library visit tomorrow" is visible

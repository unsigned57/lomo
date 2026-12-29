@android @memo @preferences
Feature: Returning to review, appearance and sync preferences

  Background:
    Given an empty workspace

  Scenario: Settings keep their reading position and separate palette previews from dark mode
    When I choose "Settings"
    And I scroll to "About Lomo"
    And I choose "About Lomo"
    And I go back
    Then the screen shows "About Lomo"
    When I scroll to "Color palette"
    And I choose "Color palette"
    Then the screen shows "Preview"
    And the screen hides "Pure black in dark mode"
    When I go back
    Then the screen shows "Color palette"
    When I choose "Theme Mode"
    Then the screen shows "Pure black in dark mode"

  Scenario: Pure black is remembered only as a preference for dark mode
    When I choose "Settings"
    And I choose "Theme Mode"
    And I choose "Dark Mode"
    And I choose "Pure black in dark mode"
    And I choose "Light Mode"
    And I go back
    Then the screen shows "Light Mode"
    When I choose "Theme Mode"
    And I choose "Dark Mode"
    And I go back
    Then the screen shows "Dark Mode (Pure black)"
    When I reopen the workspace
    And I choose "Settings"
    And I scroll to "Theme Mode"
    Then the screen shows "Dark Mode (Pure black)"
    When I choose "Theme Mode"
    And I choose "Pure black in dark mode"
    And I choose "Follow System"
    And I go back
    Then the screen shows "Follow System"

  Scenario: Review options retain the attachment filter until reset
    When I create a memo "A note without an attachment"
    And I choose "Daily review"
    And I choose "Review filters & order"
    Then the screen shows "Review recent"
    And the screen shows "Review past"
    And the screen shows "Completely random"
    When I choose "Reset"
    And I choose "Completely random"
    And I choose "Attachment"
    And I go back
    And I choose "Review filters & order"
    Then the screen shows "Has"
    When I choose "Reset"
    And I choose "Review past"
    And I go back
    Then the screen shows "A note without an attachment"

  Scenario: Sync center opens from the backup settings and returns to the feed
    When I choose "Settings"
    And I choose "Sync and backup"
    And I choose "Sync center"
    Then the screen shows "Sync center"
    When I return to the feed
    Then the memo list is empty

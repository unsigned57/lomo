@android @memo @controls
Feature: Navigation controls and gestures

  Background:
    Given an empty workspace

  @adaptive
  Scenario: The navigation drawer can be closed and reopened without losing the create action
    When I open and close the navigation drawer twice
    Then the screen shows "Create memo"
    When I choose "List filters"
    Then the screen shows "Filters"
    When I return to the feed
    Then the memo list is empty

  @gestures
  Scenario: Quick ball settings survive a restart and preview gestures do not execute their action
    When I choose "Settings"
    And I choose "Interaction and security"
    And I choose "Quick ball"
    And I choose "Reset gestures"
    And I choose "Confirm reset"
    And I choose "Swipe up"
    And I choose "No action"
    And I scroll to "↑ No action"
    Then the screen shows "↑ No action"
    When I reopen the workspace
    And I choose "Settings"
    And I choose "Interaction and security"
    And I choose "Quick ball"
    Then the screen shows "↑ No action"
    When I choose "Gesture preview"
    Then the screen shows "Recognized: New memo"
    And the screen hides "Draft editor"
    When I hold the gesture preview
    Then the screen shows "Recognized: Long press: Start recording"
    And the screen hides "Draft editor"
    When I choose "Reset gestures"
    And I choose "Confirm reset"
    And I scroll to "↑ Back to top"
    Then the screen shows "↑ Back to top"

  Scenario: The default quick ball shortcuts open a new draft and search
    When I swipe "left" on the quick ball
    Then the draft reads ""
    And the screen shows "Preview"
    When I choose "Collapse editor"
    And I return to the feed
    And I swipe "up" on the quick ball
    Then the screen hides "Draft editor"
    When I swipe "down" on the quick ball
    Then the screen shows "Search page"

  Scenario: Fuzzy search filters combine without losing the original query
    When I create a memo "八达岭长城游记"
    And I create a memo "- [ ] 八达岭长城清单"
    And I fuzzy search for "bdlcc"
    Then the memo "八达岭长城游记" is visible
    And the memo "八达岭长城清单" is visible
    When I choose "Filter results"
    And I choose "Todo"
    And I go back
    Then the screen shows "八达岭长城清单"
    And the screen hides "八达岭长城游记"
    When I choose "Filter applied"
    And I choose "Attachment"
    And I go back
    Then the screen shows "No results found"
    And the screen shows "bdlcc"
    When I choose "Clear"
    Then the screen shows "八达岭长城清单"
    And the screen shows "八达岭长城游记"
    And the screen shows "bdlcc"

  @search @regression
  Scenario: Switching from exact to fuzzy and back changes how initials are matched
    When I create a memo "八达岭长城散步"
    And I search for "bdlcc"
    Then the screen shows "No results found"
    And the memo "八达岭长城散步" is not visible
    When I choose "Switch to fuzzy search"
    Then the screen shows "八达岭长城散步"
    And the screen shows "bdlcc"
    When I choose "Clear query"
    And I choose "Search field"
    And I choose "Exact"
    And I type "bdlcc" at the cursor
    Then the screen shows "No results found"
    And the screen shows "bdlcc"
    And the screen hides "八达岭长城散步"

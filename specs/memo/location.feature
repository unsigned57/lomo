@android @memo @location
Feature: Location insertion in a memo draft

  Background:
    Given an empty workspace

  Scenario: Declining location access leaves the draft unchanged
    When I start a draft "Keep this text"
    And I choose "Insert coordinates"
    And I choose "Decline location access"
    Then the draft reads "Keep this text"
    And the screen hides "geo:"
    When I choose "Save draft"
    Then the memo "Keep this text" is visible

  @emulator_gps
  Scenario: A test location is inserted as one undoable link
    When I start a draft ""
    And I choose "Insert coordinates"
    And I accept a location fix at 31.25 north and 121.5 east
    Then the draft reads "[31.25, 121.5](geo:31.25,121.5)"
    When I choose "Undo"
    Then the draft reads ""
    When I choose "Redo"
    Then the draft reads "[31.25, 121.5](geo:31.25,121.5)"
    When I choose "Save draft"
    Then the workspace markdown contains "geo:31.25,121.5"

@core @tui @android @memo
Feature: Settings and statistics navigation

  Scenario: Opening settings and statistics shows current workspace metrics and returns to the feed
    Given a workspace containing memos:
      | First metric memo #stats  |
      | Second metric memo #stats |
    When I visit settings and return to the feed
    Then the memo "First metric memo" is visible
    And the memo "Second metric memo" is visible
    And the statistics view reports 2 active memos

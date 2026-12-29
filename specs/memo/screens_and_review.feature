@android @memo
Feature: Drawer surface navigation and daily review

  Scenario: Visiting Daily Review, Gallery, and Trash surfaces returns cleanly to the main feed
    Given a workspace containing memos:
      | Navigation anchor thought #tour |
    When I visit the "daily_review" screen and return to the feed
    And I visit the "gallery" screen and return to the feed
    And I visit the "trash" screen and return to the feed
    Then the memo "Navigation anchor thought" is visible

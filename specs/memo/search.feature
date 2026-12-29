@core @tui @android @memo
Feature: Memo search
  Users can narrow visible memos by query and restore the full feed by clearing search.

  Background:
    Given a workspace containing memos:
      | Alpha architecture notes #design |
      | Beta grocery checklist #home     |

  Scenario: Search includes matching memos, excludes non-matches, and restores on clear
    When I search for "architecture"
    Then the memo "Alpha architecture notes" is visible
    And the memo "Beta grocery checklist" is not visible
    When I clear the search
    Then the memo list shows:
      | Alpha architecture notes #design |
      | Beta grocery checklist #home     |

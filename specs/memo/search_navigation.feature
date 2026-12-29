@android @memo
Feature: Search navigation exit paths

  Scenario: Leaving search via system back and toolbar back returns cleanly to the main feed
    Given a workspace containing memos:
      | Search navigation anchor note |
    When I open search for "search-back-probe" and leave with system back
    Then the memo "Search navigation anchor note" is visible
    When I open search for "toolbar-back-probe" and leave with toolbar back
    Then the memo "Search navigation anchor note" is visible

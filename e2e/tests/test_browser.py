"""The user interface in a real browser. Needs Playwright with a browser: ``playwright install chromium``, or E2E_BROWSER=msedge or chrome for an installed one."""
import os
import re

import pytest
from playwright.sync_api import Page, expect, sync_playwright

from conftest import PASSWORD, Workspace, new_workspace

UI = os.environ.get("NEXO_UI_URL", "http://localhost:13005")


@pytest.fixture(scope="module")
def browser():
    with sync_playwright() as playwright:
        browser = playwright.chromium.launch(channel=os.environ.get("E2E_BROWSER") or None)
        yield browser
        browser.close()


@pytest.fixture
def page(browser):
    context = browser.new_context(base_url=UI, viewport={"width": 1400, "height": 1000})
    page = context.new_page()
    page.set_default_timeout(15_000)
    problems: list[str] = []
    page.on("pageerror", lambda e: problems.append(str(e)))
    page.on("console", lambda m: problems.append(m.text) if "Content Security Policy" in m.text else None)
    yield page
    if os.environ.get("E2E_SCREENSHOTS"):
        page.screenshot(path=f"{os.environ['E2E_SCREENSHOTS']}/{os.environ['PYTEST_CURRENT_TEST'].split('::')[1].split(' ')[0]}.png")
    context.close()
    assert problems == []


def sign_in(page: Page, workspace: Workspace, path: str = "/") -> None:
    page.goto(path)
    page.get_by_label("Workspace").fill(workspace.slug)
    page.get_by_label("E-mail").fill(workspace.owner.email)
    page.get_by_label("Password").fill(PASSWORD)
    page.get_by_role("button", name="Sign in").click()
    expect(page.get_by_role("navigation")).to_be_visible()


def test_sign_in_look_at_types_and_sign_out(page, shop):
    sign_in(page, shop)
    expect(page.get_by_role("row", name=re.compile("Customer"))).to_contain_text("12")
    page.reload()   # the session is renewed with the cookie
    expect(page.get_by_role("navigation")).to_be_visible()
    page.get_by_role("link", name="Schema").click()
    page.get_by_role("button", name="Order").click()
    expect(page.get_by_role("row", name=re.compile("Total"))).to_contain_text("decimal")
    page.get_by_role("button", name="Sign out").click()
    expect(page.get_by_label("Workspace")).to_be_visible()
    page.goto("/schema")
    expect(page.get_by_label("Workspace")).to_be_visible()


def test_find_change_and_follow_objects(page, shop):
    sign_in(page, shop, "/browse/Order")
    expect(page.get_by_role("heading", name="24 objects")).to_be_visible()
    page.get_by_label("Property").select_option("no")
    page.get_by_label("Condition").select_option("EQUALS")
    page.get_by_label("Value").fill("A20")
    page.get_by_role("button", name="Add filter").click()
    expect(page.get_by_role("heading", name="1 objects")).to_be_visible()
    page.get_by_role("link", name="A20").click()
    page.get_by_role("button", name="Edit").click()
    page.get_by_role("dialog").get_by_label("Status").fill("sent")
    page.get_by_role("button", name="Save").click()
    expect(page.get_by_role("dialog")).to_be_hidden()
    expect(page.get_by_role("cell", name="sent", exact=True)).to_be_visible()
    page.get_by_role("tab", name="History").click()
    expect(page.get_by_role("row", name=re.compile("status.*open.*sent"))).to_contain_text(shop.owner.email)
    page.get_by_role("tab", name="Links").click()
    page.get_by_role("link", name="customer 10").click()
    page.get_by_role("link", name="Graph").click()
    expect(page.get_by_role("img", name="Graph of linked objects").locator("canvas").first).to_be_visible()


def test_company_page_with_figures_and_sources(page, finance):
    [company] = finance.owner.gql('{ searchObjects(objectType: "Company", filter: [{property: "ticker", operator: EQUALS, value: "ALLO"}]) { items { id } } }')["searchObjects"]["items"]
    sign_in(page, finance, f"/objects/{company['id']}")
    page.get_by_role("tab", name="Values over time").click()
    page.get_by_role("button", name=re.compile("^Revenue")).first.click()
    expect(page.get_by_role("img", name="Revenue over time")).to_be_visible()
    expect(page.get_by_role("cell", name="SEC EDGAR").first).to_be_visible()
    before = page.get_by_role("row").count()
    page.get_by_label("Show replaced values").check()
    expect(page.get_by_role("row")).not_to_have_count(before)
    expect(page.get_by_text("Source: U.S. Securities and Exchange Commission, EDGAR")).to_be_visible()
    expect(page.get_by_text("Nothing here is investment or medical advice")).to_be_visible()
    page.get_by_role("tab", name="Links").click()
    expect(page.get_by_role("link", name="document").first).to_have_attribute("href", re.compile("^https://www.sec.gov/Archives/"))


def test_screener(page, finance):
    sign_in(page, finance, "/screener")
    page.get_by_label("Object type").select_option("Company")
    page.get_by_label("Figure").select_option("revenue")
    page.get_by_label("As", exact=True).select_option("CHANGE")
    page.get_by_label("Value").first.fill("11")
    page.get_by_role("button", name="Add condition").click()
    expect(page.get_by_role("heading", name=re.compile(r"^\d+ objects$"))).to_be_visible()
    first = page.locator("tbody tr").first
    expect(first).to_contain_text("%")
    expect(first).to_contain_text("2025-12-31 · edgar")
    page.get_by_label("Name of the search").fill("Growing")
    page.get_by_role("button", name="Save").click()
    expect(page.get_by_role("button", name="Growing", exact=True)).to_be_visible()


def test_a_text_fills_the_form_and_a_formula_calculates(page):
    workspace = new_workspace("parcels")
    workspace.owner.call("POST", "/api/v1/ontology/object-types", 201, json={"apiName": "Parcel", "displayName": "Parcel", "properties": [
        {"apiName": "receiver", "displayName": "Receiver", "dataType": "STRING", "isRequired": True},
        *({"apiName": name, "displayName": name.title(), "dataType": "DECIMAL"} for name in ("weight", "volume", "density"))]})
    sign_in(page, workspace, "/functions")
    page.get_by_role("button", name="New function").click()
    page.get_by_label("Name").fill("perVolume")
    page.get_by_label("Parameters, with commas").fill("weight, volume")
    page.get_by_label("Formula").fill("round(weight / volume, 1)")
    page.get_by_label("weight", exact=True).fill("10")
    page.get_by_label("volume", exact=True).fill("4")
    page.get_by_role("button", name="Try it out").click()
    expect(page.get_by_role("status")).to_have_text("= 2.5")
    page.get_by_role("button", name="Save").click()
    expect(page.get_by_text("perVolume(weight, volume)")).to_be_visible()

    page.get_by_role("link", name="Schema").click()
    page.get_by_role("button", name="Formula of Density").click()
    page.get_by_role("dialog").get_by_label("Formula").fill("perVolume(weight, volume)")
    page.get_by_role("button", name="Save").click()
    expect(page.get_by_text("= perVolume(weight, volume)")).to_be_visible()

    page.goto("/browse/Parcel")
    page.get_by_role("button", name="New", exact=True).click()
    page.get_by_text("Fill in from a text").click()
    page.get_by_label("Text").fill("Ein Paket für Velo Muster: 12,5 kg schwer und ein Fünftel Kubikmeter gross.")
    page.get_by_role("button", name="Suggest values").click()
    expect(page.get_by_text("“ein Fünftel Kubikmeter” – 50 % sure, please check")).to_be_visible()
    expect(page.get_by_role("dialog").get_by_label("Density")).to_have_count(0)
    page.get_by_role("button", name="Create").click()
    expect(page.get_by_role("cell", name="62.5", exact=True)).to_be_visible()
    page.goto("/functions")
    expect(page.get_by_role("row", name=re.compile("Parcel.density.*worked"))).to_be_visible()

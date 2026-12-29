import { test } from "node:test";
import assert from "node:assert/strict";
import { existsSync, readFileSync } from "node:fs";

/*
 * Two people take donations, and the buttons beside each face have to open that person's own pages. A mixed-up one looks right and still sends
 * someone's money to the other, so this reads where the built pages' buttons go.
 */

const DIST = new URL("../../dist/", import.meta.url);
const built = existsSync(new URL("index.html", DIST));

const GIVE = /ko-fi\.com|paypal\.|github\.com\/sponsors|buy\.stripe\.com/;
/** Whose page an address is, by the account's name in it. The Stripe link holds no name: it's rawn's (DonateSheet.kt says so too). */
const owner = (href) => (/rawnald|buy\.stripe\.com/i.test(href) ? "rawn" : /paraliyzedevo/i.test(href) ? "evo" : "nobody we know");

/** Per face on the page that has buttons to give beside it: whose it is, and where the buttons go. */
function faces(html) {
    return html.split("/people/").slice(1).map((part) => ({
        person: part.slice(0, part.indexOf(".jpg")),
        // Up to the end of that person's list. The footer's own links come after the last one.
        links: [...part.split("</ul>")[0].matchAll(/href="([^"]+)"/g)].map((m) => m[1]).filter((href) => GIVE.test(href)),
    })).filter(({ links }) => links.length);
}

for (const page of ["index.html", "gate/front.html"]) {
    test(`${page}: the buttons beside each face open that person's own pages`, { skip: !built && "run npm run build first" }, () => {
        const found = faces(readFileSync(new URL(page, DIST), "utf8"));
        for (const person of ["rawn", "evo"]) {
            const theirs = found.filter((face) => face.person === person);
            assert.ok(theirs.length, `${person} has no buttons`);
            for (const { links } of theirs) {
                assert.deepEqual(links.filter((href) => owner(href) !== person), [], `beside ${person}`);
                for (const kind of ["paypal", "github.com/sponsors"]) assert.ok(links.some((href) => href.includes(kind)), `${person} has no ${kind} button`);
            }
        }
        assert.deepEqual(found.map((face) => face.person).filter((person) => !["rawn", "evo"].includes(person)), []);
    });
}

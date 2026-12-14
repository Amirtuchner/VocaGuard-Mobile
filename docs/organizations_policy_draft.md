# Draft: privacy policy + terms changes for organizations (2026-12-14)

Status: DRAFT for Amir's review (and ideally a lawyer's) before it goes into the app
(4 languages) and vocaguard.com/privacy, /terms. Nothing here is published yet.

---

## Privacy policy

### Section 2 (Data We Process): new item

**Scam warning records.** When VocaGuard warns you about a call, our server keeps a
short record of the warning: when it happened, the type of scam, how confident the check
was, which check flagged it, the caller's number with the middle digits hidden, and a
one-way code of the caller's number (so repeat callers can be recognised without storing
the number). It contains no audio and no transcript. If you tap "Not a scam" or "It was a
scam", that answer is added to the record. Records are deleted after 30 days, or as
described in Section 5A if you belong to an organization.

### New Section 5A: Organizations (employer plans)

You can join an organization (for example your employer) with a code it gives you. The
organization then pays for your protection. While you are a member, the organization's
administrators can see, in the VocaGuard dashboard:

- the name they gave you and your phone number with the middle digits hidden;
- whether your calls are reaching VocaGuard (the date of your last protected call, or
  that the app was removed);
- your scam warnings: when, the type of scam, the caller's number with the middle digits
  hidden, how confident the check was and, unless the organization turned this off, the
  short reason from the AI check (up to 300 characters, which may quote a few words said
  on the call);
- calls you reported as a scam that VocaGuard did not flag.

The organization can choose to receive these warnings by SMS, email or to its own
systems (webhook). It never sees recordings, full transcripts, your other calls, your
contacts or your messages.

The organization decides why it uses this information and is responsible for it
(it is the controller); VocaGuard processes it on the organization's behalf.

Warnings from your time as a member are kept for the organization for up to 365 days
(or less, if the organization chose a shorter period). You can leave the organization at
any time in Settings; new warnings are then no longer shared with it. Deleting your
account deletes all your warning records, including the organization's copies.

### Section 3 (Third Parties): when email alerts are switched on

[Email provider name] sends organization alert emails. It receives the recipient's
address and the alert text described in Section 5A.

### Section 5 (Data Retention): new item

**Scam warning records:** 30 days; for organization members, as described in Section 5A.

---

## Terms of use

### New section: Organization plans

An organization may pay for VocaGuard for its members. The organization is responsible
for having the right to receive its members' scam warnings and for telling its members
what it can see. Members may leave the organization at any time in the app's Settings.

If the organization's plan ends or is paused, a member's protection continues under the
normal free-trial and subscription terms of Section 6.

Organization administrators must keep access to the dashboard secure and use the
information in it only to protect their members from fraud.

---

## Also needed before the first paying organization (not part of the app texts)

- A customer agreement for organizations, with a data processing agreement (DPA):
  VocaGuard as processor, the organization as controller.
- A short employee notice the organization can hand out when it gives the code.
- Legal check of employee-monitoring rules in Israel (the Privacy Protection Law and
  case law on monitoring employees' phones). Members opt in themselves with a code, and
  only scam warnings are shared, which should help, but a lawyer should confirm.

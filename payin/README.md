# Card-not-present payments on Android

Take a card or bank account payment that the payer enters, in the SDK's Compose form or in your own UI.
This guide is part of the [Payabli Android SDK](../README.md); set up the SDK and its session there first.

> [!IMPORTANT]
> **Notice:** This SDK is in beta. Its public interface can change in ways that aren't backward compatible. See
> [Versioning and support](../README.md#versioning-and-support).

## Requirements

### Your app

- `minSdk` 23 or higher, and the `compileSdk` the root README's [Requirements](../README.md#requirements)
  give.
- Jetpack Compose, to use the SDK's form.

### Your account

OAuth2 credentials with a permission for each operation you use:

| Operation | Permission |
|---|---|
| `capture`, `authorize`, `captureAuthorizedTransaction` | `inboundpayments_create` |
| `voidTransaction` | `inboundpayments_void` |
| `readTransaction` | `inboundpayments_read` |
| `storeMethod` | `tokens_create` |

## Before you start

### Choose the form or your own UI

- **The SDK's form** collects the details and builds the card data itself, so your code never handles a
  card number.
- **Your own UI** passes card data you collected to the direct API. Your app then handles card numbers and
  security codes, which brings it into scope for PCI DSS.

## Set up

`PayabliPayIn` runs on the SDK's session:

```kotlin
import com.payabli.sdk.payin.PayabliPayIn

val payIn = PayabliPayIn(session, entryPoint = "your-entry-point", scope = viewModelScope)
```

Create `PayabliPayIn` in a `ViewModel` and pass its `viewModelScope`, so the instance, and a submission's
outcome, survive a rotation. A form collects only the instance it was given, so an instance recreated with
the activity misses the outcome. Every call is a `suspend` function.

## Take a payment

### Use the SDK's form

`PayabliPayInForm` is a Composable card and bank account form. `operation` says what a submission does:

```kotlin
import com.payabli.sdk.payin.PayInFormSuccess
import com.payabli.sdk.payin.PayabliPayInForm
import com.payabli.sdk.payin.form.PayInFormConfiguration
import com.payabli.sdk.payin.model.PayInPaymentDetails
import com.payabli.sdk.payin.model.PayInTransactionOptions
import com.payabli.sdk.payin.payment.PayabliPayInOperation
import java.math.BigDecimal

PayabliPayInForm(
    payIn = payIn,
    operation = PayabliPayInOperation.Capture(
        PayInTransactionOptions(PayInPaymentDetails(totalAmount = BigDecimal("12.34"))),
    ),
    configuration = PayInFormConfiguration(),
    onCompleted = { succeeded ->
        when (succeeded) { // store the ID; don't log it
            is PayInFormSuccess.Payment -> order.paymentTransId = succeeded.result.transaction?.paymentTransId
            is PayInFormSuccess.Method -> order.storedMethodId = succeeded.storedMethod.storedMethodId
        }
    },
    onFailed = { error -> /* error.type says why it failed; see Outcomes and errors */ },
    onMethodChanged = { },
)
```

The form's postal code boxes take a five-digit US ZIP on a number keyboard. Each keeps digits 0 to 9 only, five at
most, so a pasted ZIP+4 keeps its first five digits, and the form can't be submitted until each is exactly five
digits. A billing ZIP the payer types replaces the `billingZip` in your `PayInCustomerData`.

#### Reprice on the postal code

If your fee depends on the payer's postal code, pass `onPostalCodeChanged`. It's optional; leave it out when you don't
need it.

```kotlin
onPostalCodeChanged = { postalCode -> viewModel.reprice(postalCode) }, // a String, or null; don't log it
```

- It gives you the postal code the method on screen asks for: the card's for a card, the billing one for a bank
  account. Card and bank account numbers stay in the form.
- It's called when that postal code is valid and differs from the last one you got, not on every keystroke. A form
  that opens over a postal code already typed gives it once.
- `null` means the last postal code you got no longer stands: the payer or your configuration changed the method to one
  that has none yet, your configuration removed the field, or the form emptied itself. After a success, `null` arrives
  before `onCompleted`. The payer editing or erasing the postal code doesn't send `null`.
- Pass the callback from the start. One passed later hears the next change only, not a postal code already typed.
- Keep the last postal code while the form stays at the same place in your app. It isn't sent again after a rotation or
  when the form returns there. When you open a form for the same `payIn` somewhere else, start again from the amount
  without a postal code: that form gives a code already typed once more, but no `null` when it opens on a method that
  has none.
- When the method and the postal code change together, `onMethodChanged` is called first.
- The postal code is the payer's personal data. Don't log it.

#### Hold Pay while you reprice

Pass `holdsSubmit = true` to keep Pay off while your app works out a new amount, so a tap can't submit the old one. The
button keeps its text and shows a spinner, and the rest of the form stays usable. A tap on it is dropped, not kept for
later. Start the hold before `onPostalCodeChanged` returns. The fee in this example depends on the postal code only:

```kotlin
data class Price(val total: BigDecimal, val isHeld: Boolean = false)

class CheckoutViewModel(private val fees: Fees) : ViewModel() {
    private val standardTotal = BigDecimal("12.34")
    private var latestCall = 0
    val price = MutableStateFlow(Price(standardTotal))

    fun reprice(postalCode: String?) {
        val call = ++latestCall // every call, null included, makes the answers before it out of date
        if (postalCode == null) { // no code to price by, so nothing to wait for
            price.value = Price(standardTotal)
            return
        }
        price.update { it.copy(isHeld = true) } // before the callback returns
        viewModelScope.launch {
            val total = try {
                fees.totalFor(postalCode)
            } catch (e: IOException) { // add the other exceptions your lookup throws
                standardTotal // the lookup failed: release with the total you charge without it
            }
            if (call != latestCall) return@launch // the answer to an older call
            price.value = Price(total) // the new total and the release together
        }
    }
}
```

```kotlin
val price by viewModel.price.collectAsState()

PayabliPayInForm(
    payIn = payIn,
    operation = PayabliPayInOperation.Capture(
        PayInTransactionOptions(PayInPaymentDetails(totalAmount = price.total)),
    ),
    configuration = PayInFormConfiguration(),
    holdsSubmit = price.isHeld,
    onCompleted = { },
    onFailed = { },
    onMethodChanged = { },
    onPostalCodeChanged = viewModel::reprice,
)
```

- Change the state you read `holdsSubmit` from on the main thread, before the callback returns. The form takes no tap
  between the payer's change and that hold. A hold you start later, after a suspending call or from another thread, or
  one that reaches the form through a background dispatcher, can come after a tap that submits the old amount.
- If your fee depends on the method too, start both the hold and the lookup in `onMethodChanged`, and work out one
  amount from both. It's covered the same way as long as you also pass `onPostalCodeChanged`. Don't wait for a postal
  code call to start the lookup: `onMethodChanged` can be the only call. `null` follows it only when a postal code you
  got earlier no longer stands. Don't release on that `null`: release when the amount for the method is ready.
- Release every hold you start, also when the lookup fails and when the postal code is `null` and you have nothing else
  to work out. The form never releases one, so Pay stays off until you do. Catch every exception your lookup can throw.
- Pass the new `operation` and `holdsSubmit = false` together. If you keep them in two places, change the `operation`
  first.
- While Pay is held, the summary shows the amounts in the `operation` the form has.
- A payment the payer already submitted isn't held, and still reaches `onCompleted` or `onFailed`.
- You can hold Pay for any other reason to reprice, such as a coupon or a quantity, with or without
  `onPostalCodeChanged`. That hold stops taps only once it's drawn, so a tap just before that submits the old amount.

### Call the API from your own UI

Pass the card number and security code as `String`s. The request copies them into buffers that can't be read
back, and keeps no `String` of its own. Each call sends from its own copy and overwrites that copy however the call
ends, so the same request can be sent again, including as a retry.

Pass the expiry as a month and a four-digit year. Before anything is sent, the call refuses a month outside 1 to 12, a
year that isn't four digits, a year after 2099, or an expiry before the current month, with
`PayInException.InvalidInput` at `paymentMethod.cardexp`.

Pass the postal code as a five-digit US ZIP. Before anything is sent, the call refuses a value that isn't exactly five
digits, 0 to 9, once leading and trailing whitespace is trimmed, with `PayInException.InvalidInput` at
`paymentMethod.cardzip`. A ZIP+4 is refused, not cut to five digits. The `billingZip` in `PayInCustomerData` is sent
trimmed, without this check.

```kotlin
import com.payabli.sdk.payin.model.PayInCardData
import com.payabli.sdk.payin.model.PayInPaymentDetails
import com.payabli.sdk.payin.model.PayInPaymentMethod
import com.payabli.sdk.payin.model.PayInRequest
import com.payabli.sdk.payin.model.PayInTransactionOptions
import java.math.BigDecimal

val result =
    payIn.capture(
        PayInRequest(
            paymentMethod = PayInPaymentMethod.Card(
                PayInCardData(
                    cardNumber = cardNumber,
                    expiryMonth = 12,
                    expiryYear = 2030,
                    securityCode = securityCode,
                    holderName = "Jane Doe",
                    postalCode = "12345",
                ),
            ),
            options = PayInTransactionOptions(PayInPaymentDetails(totalAmount = BigDecimal("12.34"))),
        ),
    )

result.onSuccess { order.paymentTransId = it.transaction?.paymentTransId } // store it; don't log it
```

In sandbox, use Payabli's [test cards](https://docs.payabli.com/guides/test-accounts-reference).

### Store a payment method and charge it later

`storeMethod` saves a card or bank account and returns its stored ID. The form does the same with
`PayabliPayInOperation.StoreMethod()`. To charge a saved method, pass
`PayInPaymentMethod.Stored(PayInStoredMethodType.Card, storedMethodId)` as the payment method.

### Authorize, then capture

`authorize` holds an amount on a card, a stored card or a cloud device without charging it. The form authorizes
a card only. `captureAuthorizedTransaction` captures that
authorization later, and `voidTransaction` releases it or voids a transaction that hasn't settled.

### Retry safely

A charge always sends an idempotency key, which the SDK mints and holds; you don't set one. Name each payment
with `PayInTransactionOptions.paymentReference`, or let the SDK name it. A charge whose outcome is unknown fails
with `PayInException.Unsettled`, which carries that reference. Find the transaction first where you can. To try
the same payment again, submit it with the same `paymentReference` and `attempt = PayabliAttempt.Retry`: the SDK
resends that payment's key, so the service recognizes the repeat. If the SDK holds no key for that reference, or
the service would no longer recognize it, the retry goes out under a new key. Calling again without declaring a
retry is a new payment, and naming a reference whose outcome is still unknown fails with `PAYMENT_REFERENCE_OPEN`
and isn't sent. So does the same call on a payment another `PayabliPayIn` is still sending, a declared retry
included, and a capture or void of a transaction another one is still capturing or voiding. The held key lives in
memory only, so after a restart a retry sends a new key and can charge twice. Settle the payment as
[After your app restarts mid-payment](#after-your-app-restarts-mid-payment) describes.

If the service refuses a declared retry, it arrives as `PayInException.Unsettled` with type `RETRY_REFUSED`: the
earlier attempt reached the service, and its outcome is still unknown. Check that payment before trying again.

A retry describes the same payment: the same amount, service fee, surcharge, currency and kind of payment method,
and the same `orderId` when the first attempt set one. A retry that describes a different payment fails with
`RETRY_NOT_SAME_PAYMENT` and isn't sent, and the earlier payment's key is kept for the retry that matches.

On the form, while a payment's outcome is unknown, pass only that attempt's method in `allowedMethods`. The form
then draws no method selector and keeps what the payer typed, so the total you show can't move to another method's
fee. Pass the full list again once the outcome is settled.

### After your app restarts mid-payment

The SDK holds a payment's key in memory only. When your app is closed before a capture or authorization returns,
the relaunched app holds no key for that payment, and the SDK doesn't look the payment up for you. Settle it from
your own records:

1. Set your own `orderId` on every capture and authorization, one for each payment and at most 255 characters,
   and store it before you call the SDK. The SDK sends it without spaces at either end, so store it that way too.
2. After a relaunch, for a payment whose outcome your app never received, read the payment back from your backend
   by that `orderId` before paying again:
   [`GET /api/Query/transactions/{entry}?orderId(eq)=<orderId>`](https://docs.payabli.com/developers/api-reference/query/get-list-of-transactions-for-an-entrypoint).
3. Read the `TransStatus` of every record returned, and act on the first case that matches:
   - **Any record is paid**: `1` (captured), or `11` (authorized) after an `authorize`. The payment went through.
     Show it and send nothing.
   - **Any record's outcome isn't known yet**: `10`, `11` after a `capture`, `-1`, `0`, or any other value. Query
     again later, and don't pay.
   - **No record is paid, or there is no record**: every one is `2` or `3` (declined), `5` (voided) or `-2`
     (blocked), or the query returned none. Start a new payment with `attempt = PayabliAttempt.NewPayment`, a new
     `paymentReference` and the same `orderId`.
   - **The query failed**: query again. A failed query never means no record.

Don't set `attempt = PayabliAttempt.Retry` across a relaunch. The SDK no longer holds the key, so it sends a new
one, and the payment can be charged twice if the first attempt went through.

## Outcomes and errors

Every call returns a `Result`, except when it is cancelled: cancellation is rethrown as
`CancellationException`. A cancelled `storeMethod` may already have saved the method, so read the stored
methods back before storing again. A form reports through `onCompleted` and `onFailed`: a success arrives as
a `PayInFormSuccess`, and a failure as the exception the table below matches.

A success means what the call did, which depends on the call:

| Call | A success means |
|---|---|
| `capture` | The payment was charged |
| `authorize` | An amount is held on the card. Nothing is charged until you capture it |
| `captureAuthorizedTransaction` | The held amount was charged |
| `voidTransaction` | The transaction was voided. A refused void doesn't mean the original payment wasn't charged |
| `storeMethod` | The method was saved |

The outcomes are the ones in the root README's [Handle the outcome](../README.md#handle-the-outcome). For
`authorize`, `captureAuthorizedTransaction` and `voidTransaction`, read "charged" as "held", "captured"
or "voided". Check for `PayInException.Unsettled` before you branch on `type` or `category`: an unsettled failure
keeps its cause's type and category, such as `TOKEN_EXPIRED`, so the category alone never says the payment may
have gone through.

| Result | Outcome | What to do |
|---|---|---|
| `Result.success` | Charged | Store the transaction ID |
| `PayInException.Refused`, for example a decline | Not charged | You can retry |
| `PayInException.InvalidInput` | Not charged; the request was refused before it was sent | Fix the named field |
| `PayInException.Unsettled`, or a cancellation of `capture`, `authorize`, `captureAuthorizedTransaction` or `voidTransaction` after it was called | Unknown | Read the transaction back with `readTransaction` before charging again: by `Unsettled.paymentTransId` when there is one, otherwise, after `capture` or `authorize`, read it back from your backend by your `orderId`, as [After your app restarts mid-payment](#after-your-app-restarts-mid-payment) describes. After `captureAuthorizedTransaction` or `voidTransaction`, read back the transaction ID you passed. |
| `PayInException.AlreadySubmitting` | Not charged; a submission is already running | Wait for it |
| `PayInException.ServiceError`, `PayInException.Undecodable`, on `storeMethod` | The service answered with an error, or its answer couldn't be read | Read the stored methods back before storing again. On a charge, these arrive as `Unsettled` |
| A core `PayabliException`, such as a refused credential, a rate limit or `TOKEN_PROVIDER_FAILED` | On a charge, not charged: an unknown outcome arrives as `Unsettled` instead. On `storeMethod`, a network failure may have saved the method | Branch on its `type`, or its `category` for the remedy. After a network failure on `storeMethod`, read the stored methods back before storing again |
| `PayInException.Interrupted` (form only) | On a charge, cancelled before anything was sent. On `StoreMethod`, the method may have been saved | Retry a charge. Read the stored methods back before storing again |

When a form submission fails, `onFailed` receives the exception, and whether it is a
`PayInException.Unsettled` is what says a payment may be outstanding. Check for that type before anything
else: `Unsettled` carries its cause's `type`, so the exception's `type` says why the payment failed but
never whether one may be outstanding. The form marks the fields the service rejected, and for any other
failure it draws one message chosen by the failure's `category`, never the exception's own text.

`PayInException.Refused` and `PayInException.ServiceError` carry `failure`, a `PayInFailure` with the service's
`code`, `reason`, `explanation` and `action`, and `paymentTransId`, the transaction it belongs to when the
service named one. Reconcile from either. Don't show `reason`, `explanation` or `action` to the payer, and don't
log them: they're the service's own text and can repeat what was submitted. Show the payer a message for the
error's `category`, and log its `code`.

## Reference

### Operations

| Operation | What a form submission does |
|---|---|
| `PayabliPayInOperation.StoreMethod()` | Saves the card or bank account as a stored payment method |
| `PayabliPayInOperation.Capture(options)` | Charges the payment method |
| `PayabliPayInOperation.Authorize(options)` | Authorizes a card without capturing it |

### Methods

| Method | What it does |
|---|---|
| `capture(request)` | Charges a card, bank account, stored payment method, cloud device, check or cash |
| `authorize(request)` | Authorizes a card, a stored card or a cloud device |
| `captureAuthorizedTransaction(request)` | Captures an earlier authorization |
| `voidTransaction(transId)` | Voids a transaction that hasn't settled |
| `readTransaction(transId)` | Reads a transaction back and returns its `status`. A failure of type `TRANSACTION_NOT_FOUND` means nothing is visible under that ID yet, which isn't proof no payment was made: read again later rather than charging again |
| `storeMethod(request)` | Saves a payment method and returns its stored ID |

### Form configuration

`PayInFormConfiguration` chooses what the form shows:

| Parameter | Sets |
|---|---|
| `allowedMethods`, `defaultMethod` | Card, bank account, or both, and which opens first. Pass one method to hide the method selector. For a card-only form, pass `listOf(PayInMethodType.Card)`. |
| `cardSections`, `bankSections` | The fields in each section, and their order |
| `requiredFields` | Fields the payer must fill |
| `labelLayout`, `hiddenFieldLabels` | Where labels sit, and which are hidden |
| `formatting` | How entered values are formatted |
| `cardBrandIconPlacement` | Where the card number field draws the card brand: `Leading`, `Trailing` (default) or `Hidden` |
| `failureMessagePlacement` | Where the form's failure message sits: `Top`, above the fields, or `AboveSubmitButton` (default) |
| `showsFailureMessage` | Whether the form draws its failure message. Off, the form still marks rejected fields and `onFailed` still receives every failure |

`defaultCardSections()` and `defaultBankSections()` return the instrument's fields followed by a summary
section of the amounts, titled "Payment". An inputs section with no title draws no heading. A summary section lists only `Amount`, `ServiceFee` and
`SurchargeFee`. Any other field there is refused when the configuration is built.

`PayabliPayInForm` takes `labels`, a `PayInFormLabels` for the title, subtitle, submit button, the total row's
label (`total`), field labels and placeholders, and the failure messages.
The four failure messages replace the form's own text for a failure's category, and a blank one keeps it:

| Label | Replaces, on a payment | On a save |
|---|---|---|
| `declinedMessage` | "The payment was declined. Try another payment method." | "This payment method couldn't be saved. Try another one." |
| `retryLaterMessage` | "The payment couldn't be completed. Please try again." | "The payment method couldn't be saved. Please try again." |
| `outcomeUnknownMessage` | "This payment may have gone through. Check before paying again." | "We couldn't confirm the payment method was saved." |
| `otherMessage` | "The payment couldn't be completed." | "The payment method couldn't be saved." |

A failure whose outcome is unknown, `PayInException.Unsettled`, takes `outcomeUnknownMessage` whatever its cause's
category.

With no `submitButton`, the button names the operation: "Pay" for a capture, "Authorize" for an
authorization and "Save" for a stored method, with "Paying…", "Authorizing…" and "Saving…" while it runs.

`PayInSummaryRows` gives each summary row as the form draws it, for an app that draws its own:
`labelText` and `totalLabelText` for the labels, `rowAmount` and `totalRowAmount` for the figures, and
`formattedAmount` for a figure as text. A `null` figure means the row isn't drawn. The summary has no Amount
row, so `rowAmount(PayInField.Amount, …)` is always `null`.

### Styling

The form takes its colors, type and shapes from your app's `MaterialTheme`, so light, dark and dynamic
color apply with nothing passed. `PayabliPayInFormDefaults.style(PayInFormStyleOverrides(...))` changes
single values, and `style` on the form or `LocalPayInFormStyle` applies a `PayInFormStyle` to one form or
to every form in a tree.

### Accessibility

- Each field is named for a screen reader when its visible label is hidden or drawn above it.
- A field's error is reported on the control itself.
- The reveal and hide control, the expiry picker and the card-brand mark carry labels.
- The security code is masked, and so is the account number while `masksAccountNumber` is on, which is the
  default.
- Secret fields open a number-password keyboard.
- The summary rows are read as one item.
- Expiry picker rows are at least 48dp, with radio roles.

## Go live

- `PayabliEnvironment.PRODUCTION` and a production entry point, with credentials carrying the permissions
  in [Requirements](#requirements).
- Production card details only. The sandbox test cards don't work in production.
- The transaction ID stored with every order, so any outcome can be reconciled.

## Related docs

- [Payabli Android SDK](../README.md): setup, the token endpoint, outcomes and go-live
- [Tap to Pay on Android](../taptopay/README.md)
- [Sample app](../example/README.md): `demo/simple/SimpleCaptureScreen.kt` is the smallest capture
- [Pay In API reference](https://docs.payabli.com/developers/api-reference/moneyin/get-details-for-a-processed-transaction)
